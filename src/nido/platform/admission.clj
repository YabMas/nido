(ns nido.platform.admission
  "The host-wide admission gate for the machine's memory and cores: every process that starts
   heavy work — an agent run, a session bring-up, a fukan reading — takes a lease here first, and
   waits until the start fits.

   A start of kind k is admitted when MemAvailable, less what every live lease still owes, covers
   k's measured cost plus `headroom-bytes`, and while memory pressure is at or below
   `pressure-threshold`, both the runtime's own (`nido.platform.host`: /proc's MemAvailable, and
   PSI where its kernel keeps it — OrbStack's VM keeps none). A reading the host will not give
   waives only its own condition: the
   start goes ahead with a warning on stderr, and `status` says the gate is unmeasured. Nothing
   here stops, signals or throttles a process that is already running; the most it does is say, on
   a waiting start's description, whose room of a kind that gives it up (`yielding-kinds`) would
   let that start in (`room-wanted?`), for the process that owns that work to end it.

   A start whose request the host could not cover with nothing else on it is refused at once, with
   the figures (`never-fits`). One that would stay out though every start that will end had ended —
   what is up holds the memory: sessions, which only a person ends — keeps its place and holds back
   none behind it that fits (`shut-out?`), and `status` names those sessions
   [order-is-class-then-arrival].

   A start nested in a live lease is made by one that holds memory and waits on it, so it is not
   held for what such openers have yet to use, nor, while no other nested start runs, for the
   headroom (`memory-decision`) [no-hold-and-wait]: two openers never hold each other's back.

   A start may also request CPU, `:cpu` in centicores (100 is one core); one that requests none is
   never held on CPU. The capacity is the host's cores less one, kept for the person and the
   system (`cpu-capacity`), and a request larger than it is clamped to it, so every request can
   fit. What a live lease still reserves is its CPU less what the leases nested in it draw from it
   (`cpu-owed`). A start not nested in a live lease is admitted while the larger of what the
   leases reserve and the CPU busy — the runtime's 1-minute load average — plus its request, fits
   the capacity — the
   reservations cover the load average's lag behind starts just admitted, the load covers CPU used
   outside every lease — or whatever either reads while no lease reserves CPU, so the gate always
   admits one. A start nested in a live lease draws on its parent's unspent CPU first; what it
   asks beyond that, its excess, is judged on the load alone (and on the excesses admitted in the
   last `excess-lag-ms`, which the load cannot show yet), never on reservations: a parent waiting
   on its nested start holds a reservation but burns almost nothing, so reservations alone could
   hold two parents' nested starts behind each other forever. While no lease admitted with an
   excess is live on the machine, a nested start's excess is admitted whatever the load, so one
   always runs. Once admitted, an excess counts in what the leases reserve like any lease.

   Every start writes a description of itself, one file per start, under the machine-wide gate's
   directory for the gate protocol this code declares (`gate-protocol`, `gate-dir`) — in nido's
   runtime the machine directory is on the clutch's home volume, so the core, intake, the cli and
   every Job read one gate — or under the gate of its own `NIDO_ADMISSION_ROOT` names,
   which every `bb nido:test` run gets: `<id>.edn` says what the start is, what it requests, the
   container (`:host`) its taker runs in and, once it has one, the container its work lives in.
   Whether it holds is read off the kernel at every reading, never kept
   [held-is-read-off-the-kernel], as `lease-ends` says for its kind: a waiting start while the process that took it lives; an admitted
   one while the Enclosure its dispatcher's Job runs in (`contain!`) has a process, and, naming no
   Enclosure, while the process that took it lives. A process's life is a lock on `<id>.lock`
   beside its description, taken before the description is written and held for as long as the
   process lives (`claim-lock!`): the kernel lets it go at any death, SIGKILL included, and every
   container of the clutch shares the kernel and the volume, so any reader tells — held, it lives;
   free, it is gone (`taker-state`) — and asks no runtime. A lock that cannot be tested reads as
   held, and `status` names it. A description nothing holds is stale, and whoever reads it deletes
   it; one that does not parse is read as no start and named in `status` (`read-descriptions`, the
   one place a description is parsed). An Enclosure's lease therefore outlives the dispatcher that
   took it, while a wrapper's ends with the wrapper, whatever it left running. Every decision is
   made under one lock, `gate.lock`, so two processes never admit against the same free memory.

   What a start still owes is derived at every reading, never stored: its request, less what its
   container uses now — an Enclosure's memory, or the resident memory of a wrapper and
   its descendants, each process counted for the innermost start only [admit-on-observed-headroom];
   one whose use this process cannot read owes its whole request (`used-bytes`). A start made inside a leased process learns
   its lease from the `NIDO_ADMISSION_LEASE` environment variable, or, in the leasing process
   itself, from the leases it holds — and draws on that lease first.

   A start whose work runs in containers it starts through a daemon (`reserve-container!`) is in the containers' pool: the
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
   [nido.platform.enclosure.container :as container]
   [nido.platform.host :as host]
   [nido.platform.launch :as launch]
   [nido.platform.sealed :as sealed])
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
  "What must stay free beyond a start's own cost (`host/held-back-bytes`). On 2026-11-28 this host (89 GiB, 7 GiB swap,
   already full) read MemAvailable 51 GiB with a dozen session JVMs up, and the 2026-11-27 OOM
   came with MemAvailable near zero; 4 GiB keeps the kernel's page cache and the processes
   nothing leases (the desktop, a person's editor) out of the reclaim that ended in that kill."
  host/held-back-bytes)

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
   short of the thrashing that preceded the 2026-11-27 OOM."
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
   the memory cap an allocation of the :job class is placed under, as the Enclosure port gives it
   (`enclosure/make`, its driver's caps for the class) — the cap a Job's container runs under — so
   an unmeasured start reserves no more than the kernel would let it use, and never runs ungated.
   Where no driver encloses here (a verb a person runs from a host checkout, outside the runtime,
   before any harness registers one), the container driver's: the cap that Job would run under in
   the runtime."
  []
  (let [owner {:kind :verb :id "admission"}]
    (:memory (:caps (try (enclosure/make owner :job {})
                         (catch clojure.lang.ExceptionInfo e
                           (if (= :outside-runtime (:reason (ex-data e)))
                             (enclosure/make owner :job {:driver :container})
                             (throw e))))))))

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

(def yielding-kinds
  "The kinds whose start gives its room up to one that waits for it: fukan's explorer, a drawing a
   person can have drawn again. The gate only names such a lease as wanted (`room-wanted?`); the
   process that owns the work ends it. One of these kinds never wants another's room, so two
   dashboards' explorers cannot end each other in turn."
  #{:explorer})

(def yield-after-ms
  "How long a start of a `yielding-kinds` kind holds before its room may be wanted: long enough to
   be built (about a minute, measured 2026-12-22) and looked at, so a page that starts it again
   each time it is ended costs one build in this long, whatever waits."
  120000)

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

(def ^:private gate-protocol
  "The version of the gate protocol this code speaks: the files a start writes in the gate's
   directory and how each is read. Releases, checkouts and long-running processes of different
   revisions run on one machine at once, and a reader deletes a description it reads as stale; so a
   change that would make this code delete or misread a live start's description another revision
   writes, or that one do so to this code's, takes the next version, and with it a directory the
   other never opens (`gate-dir`). `nido.platform.admission-protocol-test` pins what this version
   means. Gates of two versions do not see each other's leases: until the older processes end, each
   accounts for the other's work only through the machine's free memory and load. A new sort of
   start needs no new version where its descriptions go in files older code never opens
   (`pool-suffix`).

   Version 1 told a start's life by its taker's pid and its cgroup; version 2 tells it by the lock
   file beside its description, which version 1 neither writes nor reads."
  2)

(def ^:private unversioned-root
  "The gate directory of all code from before protocol versions were declared, which may still be
   running: no declared version uses it."
  "/tmp/nido-admission")

(defn- gate-dir
  "The machine-wide gate's directory for gate protocol `version`: version 1's beside the unversioned
   one, a later one's in the machine directory, which in nido's runtime is on the clutch's home
   volume, mounted in every container of the clutch."
  [version]
  (if (= 1 version)
    (str unversioned-root "-v1")
    (str (clutch/machine-dir) "/admission/gate-v" version)))

(defn- host-root
  "The machine-wide gate's directory for this code's protocol: one for every process of the machine
   directory that speaks it, whatever nido home it runs under — a gate keyed by `NIDO_HOME` would
   be one gate per home, each admitting without the others' leases."
  []
  (gate-dir gate-protocol))

(defn- host-roots
  "Every directory that is, or was, a machine-wide gate's: this protocol's, each earlier one's and
   the unversioned one."
  []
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
  (if (and test-run? (not (str/blank? declared))) declared (host-root)))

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

(defn- open-channel ^FileChannel [f]
  (FileChannel/open (.toPath (io/file f))
                    (into-array OpenOption [StandardOpenOption/CREATE StandardOpenOption/WRITE])))

(defn- canonical [f] (.getCanonicalPath (io/file (str f))))

(defn- host-gate?
  "Whether `root` may be a machine-wide gate's directory (`host-roots`), by whatever path names it.
   Compared without case — before the gate's directory exists, canonicalising cannot settle a
   name's case — and, where both exist, as the same file. A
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
           (host-roots)))))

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
         :total-bytes (when (pos-int? (:total-bytes r)) (:total-bytes r))
         :cores (if (pos-int? (:cores r)) (:cores r) (.availableProcessors (Runtime/getRuntime)))}))))

(defn- ^:dynamic *read-host*
  "One reading of the runtime (`nido.platform.host/read-host`): `{:available-bytes :pressure
   :processes :load :cores :total-bytes}` — each but `:cores` nil where the host will not give it.
   `:processes` is `[{:pid :ppid :rss-bytes}]`, this container's own, read from /proc: a process
   container's memory is read from it. `:load` is the CPU busy, in cores: the 1-minute load
   average. A gate of its own may declare its reading instead (`declared-reading`)."
  []
  (or (declared-reading (str (*root*)) (System/getenv reading-env))
      (let [h (host/read-host {:path (System/getProperty "user.home")})]
        {:available-bytes (get-in h [:memory :available-bytes])
         :total-bytes     (get-in h [:memory :total-bytes])
         :pressure        (:pressure h)
         :processes       (:processes h)
         :load            (get-in h [:load :one])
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

(defn- described?
  "Whether start `id` has a description, of either sort."
  [id]
  (boolean (some #(.exists ^File (record-file id %)) [suffix pool-suffix])))

;; A start's record is a DESCRIPTION it writes of itself — what it is, what it requests, when it
;; arrived and the CONTAINER its work lives in — and whether it holds is read off the kernel, never
;; kept: while the process that took it holds its lock file, or, once it names an Enclosure, while
;; that has a process. Admission writes no end of a start whose work the kernel holds: a
;; description nothing holds is stale, and any reader deletes it.

(defn- lock-file
  "The file start `id`'s taker holds an exclusive lock on for as long as it lives."
  [id]
  (file (*root*) (str id ".lock")))

(defonce ^{:private true
           :doc "The locks this process holds, by start id: `{:channel :lock :record}`, the open
   channel its lock lives on, the lock file and the description it is for. A process's file locks
   all go when it closes any descriptor on the file, so nothing here opens a lock file named in
   this map: a start of this process's own is known by being in it."}
  locks
  (atom {}))

(def ^:private lock-monitor
  "Serializes this process's threads over the lock files: two testing one file at once would each
   read the other's test as its holder."
  (Object.))

(def ^:private take-over-ms
  "How long `claim-lock!` asks for a lock again: another process's test of it holds it for an
   instant."
  500)

(defn- claim-lock!
  "Hold start `id`'s lock from now until this process ends or lets it go (`drop-lock!`): true once
   held, false where another process holds it. The lock is not inherited by what this process
   starts, and stays with the process through an exec."
  [id]
  (locking lock-monitor
    (or (contains? @locks id)
        (let [f        (lock-file id)
              ch       (open-channel f)
              deadline (+ (System/currentTimeMillis) take-over-ms)
              got?     (try (loop []
                              (cond (.tryLock ch)                             true
                                    (> (System/currentTimeMillis) deadline) false
                                    :else (do (Thread/sleep 10) (recur))))
                            (catch Throwable t (.close ch) (throw t)))]
          (if got?
            (swap! locks assoc id {:channel ch :lock f})
            (.close ch))
          got?))))

(defn- drop-lock!
  "Let start `id`'s lock go, where this process holds it, and delete its lock file."
  [id]
  (locking lock-monitor
    (when-let [{:keys [^FileChannel channel lock]} (get @locks id)]
      (swap! locks dissoc id)
      (try (delete-if-exists! lock) (finally (.close channel))))))

(defn- drop-forgotten-locks!
  "Let go of every lock this process holds for a start whose description another reader deleted."
  []
  (doseq [id (keys @locks) :when (not (described? id))] (drop-lock! id)))

(defn- drop-leftovers!
  "Delete what a start killed as it was being taken or written left behind: a lock file nothing holds,
   or a half-written description, beside no description. Called under the gate, where every start takes
   its lock and writes its first description, so none is between the two."
  []
  (locking lock-monitor
    (doseq [^File f (.listFiles (io/file (str (*root*))))
            :let [n (.getName f)
                  [_ id kind] (re-matches #"(.+?)(\.lock|\.(?:edn|pool)(?:\.[0-9a-f-]{36})?\.tmp)" n)]
            :when (and id (not= n "gate.lock") (not (contains? @locks id)) (not (described? id)))]
      (if (= ".lock" kind)
        (try (with-open [ch (FileChannel/open (.toPath f) (into-array OpenOption [StandardOpenOption/WRITE]))]
               (when (.tryLock ch) (delete-if-exists! f)))
             (catch Exception _ nil))
        (delete-if-exists! f)))))

(defn- taker-state
  "Whether the process that took start `id` lives, as its lock says: :held while it does, :free once
   it is gone — or its description is, deleted meanwhile with its lock file — and :untested where
   the lock cannot be tested: no lock file beside the description, or one that cannot be read. A
   start of this process's own is :held, its file never opened."
  [id]
  (locking lock-monitor
    (if (contains? @locks id)
      :held
      (try
        ;; Shared, so two readers testing one lock at once never read each other as its holder.
        (with-open [ch (FileChannel/open (.toPath (lock-file id)) (into-array OpenOption [StandardOpenOption/READ]))]
          (if (.tryLock ch 0 Long/MAX_VALUE true) :free :held))
        ;; An overlapping lock of this process's own.
        (catch IllegalStateException _ :held)
        (catch java.nio.file.NoSuchFileException _ (if (described? id) :untested :free))
        (catch Exception _ :untested)))))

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

(def ^:private ^:dynamic *container-call*
  "The bounded call a container is read through. A read of every description (`read-descriptions`)
   binds one that answers a repeated command from its first answer, so every container it reads is
   read from one listing of the processes, however many starts hold."
  (fn [argv opts] (launch/call! argv opts)))

(declare foreign?)

(defn- ^:dynamic *read-container*
  "What the runtime says of Enclosure `container` now: `{:live? bool :used-bytes n :members
   [pid…]}`. An {:enclosure id} lives while its driver lists a member (`enclosure/members`), which is
   not asked of a Job container whose cgroup says it holds a process (`container/populated?`) — its
   members, processes of no container of ours, are then left out — and
   uses what the driver samples. A population that cannot be read counts as live — so does every
   Enclosure to a process that reaches no runtime (`container/delegated?`), which would ask the
   core once per Enclosure; a memory that cannot be read is nil, `:unread? true` beside it, and the
   start then owes its whole request. What a CI Job uses is what the containers its CI created use too
   (`container/ci-used`): they are what its request is for, so where those could not be listed its
   memory is unread too. An Enclosure no driver here made (`enclosure/made-here?`) — a process group the test
   suite runs a child in, inside its own container — has no reading at all: `:foreign? true`."
  [container]
  (cond
    (and (:enclosure container) (container/delegated?)) {:live? true :unread? true}

    (foreign? container) {:live? false :foreign? true}

    (:enclosure container)
    (let [up? (try (container/populated? *container-call* (:enclosure container)) (catch Exception _ nil))
          m   (when-not up?
                (try (enclosure/members *container-call* (:enclosure container))
                     (catch Exception e {:unavailable true :why (ex-message e)})))]
      (cond
        (:unavailable m)                      {:live? true :unread? true}
        (and (not up?) (empty? (:members m))) {:live? false}
        :else (let [used (try (get-in (enclosure/sample *container-call* (:enclosure container))
                                      [:usage :mem-bytes :value])
                              (catch Exception _ nil))
                    ;; no Job on a host outside the runtime has containers of its CI's
                    ci   (cond (nil? used) nil
                               (container/runtime?) (try (container/ci-used *container-call*) (catch Exception _ nil))
                               :else {})
                    used (when ci (+ used (get ci (:enclosure container) 0)))]
                (cond-> {:live? true :used-bytes used}
                  m           (assoc :members (:members m))
                  (nil? used) (assoc :unread? true)))))

    :else {:live? true}))

(def ^:private last-standing
  "The last figure this process read of what the clutch's always-on containers use, or nil."
  (atom nil))

(defn- ^:dynamic *read-standing*
  "The memory the clutch's containers that are always up use now (`container/always-on`), in bytes;
   the last figure this process read where it cannot be read now, nil where it never read one. 0
   outside the runtime, where there are none."
  []
  (if (container/runtime?)
    (if-let [now (try (container/always-on *container-call*) (catch Exception _ nil))]
      (reset! last-standing now)
      @last-standing)
    0))

(defn- ^:dynamic *own-host*
  "The container this process runs in, as its hostname names it, in nido's runtime — a role
   container's name, a Job container's id: whose process table a description's pids are of — else
   nil: every process of a host outside the runtime shares one process table."
  []
  (when (container/runtime?)
    (or (not-empty (System/getenv "HOSTNAME"))
        (try (.getHostName (java.net.InetAddress/getLocalHost)) (catch Exception _ nil)))))

(defn- local?
  "Whether `rec` was described by a process of this one's container — its pids are then this
   process's to read."
  [rec]
  (= (:host rec) (*own-host*)))

(defn- enclosure-tag []
  (not-empty (System/getenv "NIDO_ENCLOSURE")))

(defn- ^:dynamic *own-tag*
  "The id of the Enclosure this process was started inside, as its environment names it
   (`NIDO_ENCLOSURE`, the marker every process the launcher starts in one carries and passes on).
   In the runtime one that carries none — the container's own command, what `docker exec` runs —
   is in the container's own Enclosure (`container/self-id`), the one the launcher names to what
   such a process starts beside itself: so a verb and the verb it runs beneath it read one tag.
   Outside the runtime, nil where the environment names none."
  []
  (or (enclosure-tag)
      (when (container/runtime?) (container/self-id))))

(defn- write-record!
  "Replace `id`'s record in one rename, so a reader sees the old record or the new, never half. What
   a reader read of its container is not part of it."
  [{:keys [id] :as rec}]
  (let [end (if (:pool rec) pool-suffix suffix)]
    (sealed/write-new! (record-file id end) (pr-str (dissoc rec ::reading ::aside)))))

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
  ;; A half-written copy, which a write killed midway leaves, goes with `drop-leftovers!`.
  (end-all! (conj (vec (for [end [suffix pool-suffix]]
                         #(delete-if-exists! (record-file id end))))
                  ;; Its own lock is let go through the channel that holds it, never by its path alone.
                  #(if (contains? @locks id) (drop-lock! id) (delete-if-exists! (lock-file id))))))

(declare with-gate*)

(def ^:private ^:dynamic *in-gate*
  "True on a thread that holds the gate (`with-gate*`)."
  false)

(defn- forget-stale!
  "Delete start `id`'s files, its description's ending in `end` and read stale as `text`: under the gate, and only while its description still
   says that — a dispatcher that asks for a place it keeps takes it up again there, and its lock file
   is never taken from under it."
  [id end text]
  (let [f #(when (= text (try (slurp (record-file id end)) (catch Exception _ nil))) (forget! id))]
    (if *in-gate* (f) (with-gate* f))))

(defn- container-shape?
  "Whether `c` is a container every reader can take: `{:pid int :start int?}` or
   `{:enclosure string}`, each with an optional `:tag` string — no field of another type."
  [c]
  (and (map? c)
       (or (nil? (:tag c)) (string? (:tag c)))
       (cond
         (contains? c :pid)       (and (int? (:pid c)) (or (nil? (:start c)) (int? (:start c))))
         (contains? c :enclosure) (string? (:enclosure c))
         :else                    false)))

(defn- parse-description
  "A description file's `text` as the one trusted shape every reader takes, or nil where it is not
   one: an id, a kind, a state (:waiting or :admitted — :leased, an older release's name for
   :admitted, read as it), a holder pid, an arrival and a request in bytes (an older release's
   :cost-bytes read as it); the container its taker runs in (:host), where it names one; a
   container, where one is named, `{:pid}` or `{:enclosure}`;
   a class, :person, :unit or :background — :background where it states none; each optional
   field of its own type where present — :awaits, the Enclosure an admitted start's
   work is to run in before a process runs there, `{:enclosure}`, with when it was named
   (:awaited-at) and when its process was started (:began-at, `began!`); :wants, the leases whose
   room a waiting start wants (`room-wanted?`); :uncosted, true where its kind has no measured cost
   and it requests its cap; :endless, true where it said, as it was taken, that it has no end of its
   own (`endless?`). Nothing else it holds is kept."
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
                            :asked-at int? :host string?
                            :key string? :pool string? :contained-at int? :admitted-at int? :awaited-at int?
                            :began-at int? :uncosted true? :endless true?
                            :awaits #(and (map? %) (string? (:enclosure %)))
                            :wants #(and (sequential? %) (every? string? %))}))
          (-> (select-keys m [:id :kind :state :holder :holder-start :arrival :request-bytes :class
                              :nested-in :cpu :excess :key :pool :container :contained-at :admitted-at
                              :awaits :awaited-at :began-at :asked-at :host :wants :uncosted :endless])
              ;; A start that states no class — an older release's among them — is :background.
              (update :class #(or % :background))
              (cond-> c (assoc :container (select-keys c [:pid :start :enclosure :tag])))))))))

(def lease-ends
  "Every kind of start the gate holds, by the kind `lease-kind` gives its description, with what
   ends it: `:held-by`, what keeps it, each read off the kernel through the runtime or a file lock,
   or bounded by a clock, and never off a pid or a process group; and `:ends`, the end in words.

     :lock       the kernel's lock on the start's lock file, held by the process that took it
     :enclosure  a process in the Enclosure the start names or awaits
     :grace      a clock that runs from a moment the description states
     :job-end    its taker's withdrawal of it (`release!`) once its Job's end is recorded

   `reading-of` reads a start by this table alone: a kind it does not name holds nothing."
  {:waiting            {:held-by #{:lock}
                        :ends    "it is admitted, or the process waiting for it ends"}
   :waiting-asked      {:held-by #{:lock :grace}
                        :ends    "it is admitted, its dispatcher has not asked for it for `starved-hold-ms`, or its dispatcher ends"}
   :process            {:held-by #{:lock}
                        :ends    "the process that took it ends: a verb, a wrapper, a session's start"}
   :unplaced           {:held-by #{:lock :job-end}
                        :ends    "its taker releases it or ends"}
   :reservation        {:held-by #{:lock}
                        :ends    "the process that runs the containers it is for ends"}
   :awaiting-enclosure {:held-by #{:enclosure :lock :grace :job-end}
                        :ends    "its Enclosure ran and emptied; or, before anything ran there, its taker withdraws it, or its taker ended `await-start-grace-ms` ago"}
   :began              {:held-by #{:enclosure :grace :job-end}
                        :ends    "its Enclosure is empty `await-start-grace-ms` after its process was started, or its taker withdraws it"}
   :foreign-enclosure  {:held-by #{:lock :job-end}
                        :ends    "its Job's end is recorded and its taker withdraws it, or its taker ends"}
   :enclosure          {:held-by #{:enclosure}
                        :ends    "the last process of its Enclosure ends"}})

(defn- foreign?
  "Whether `container` is an Enclosure no driver here made (`enclosure/made-here?`)."
  [container]
  (boolean (and (:enclosure container) (not (container/delegated?))
                (not (enclosure/made-here? (:enclosure container))))))

(defn- lease-kind
  "The kind of start `rec` describes, a key of `lease-ends`."
  [{:keys [state container awaits began-at asked-at pool]}]
  (cond
    (= :waiting state)     (if asked-at :waiting-asked :waiting)
    pool                   :reservation
    (:pid container)       :process
    (:enclosure container) :enclosure
    (nil? awaits)          :unplaced
    (foreign? awaits)      :foreign-enclosure
    began-at               :began
    :else                  :awaiting-enclosure))

(defn- reading-of
  "What holds `rec` at `now`, or nil once nothing does — it is then stale; `:untested? true` where
   that is only that its lock cannot be tested. Read as the start's kind says (`lease-ends`): held
   while the Enclosure it names or awaits has a process; else while the process that took it lives
   (`taker-state`), where its kind is held so; else within its kind's grace. A place `try-admit!`
   keeps needs both its taker and its grace: it is kept only while its dispatcher keeps asking.

   A container is named only once it has a process (`contain!`), so an empty one has ended, never
   yet to start. A Job whose process was started (`began!`) no longer holds for its taker's sake,
   so work that ran and ended before anything named its Enclosure holds nothing past the grace
   [held-is-read-off-the-kernel]."
  [{:keys [id container awaits awaited-at began-at asked-at] :as rec} now]
  (let [kind   (lease-kind rec)
        by     (get-in lease-ends [kind :held-by] #{})
        within (fn [since ms] (and since (< (- (long now) (long since)) (long ms))))
        lock   (fn [] (case (taker-state id) :held {:live? true} :untested {:live? true :untested? true} :free nil))
        in     (when (by :enclosure)
                 (let [r (*read-container* (or container awaits))] (when (:live? r) r)))]
    (cond
      in                              in
      (= :waiting-asked kind)         (when (within asked-at starved-hold-ms) (lock))
      :else (or (when (by :lock) (lock))
                (when (and (by :grace) (within (or began-at awaited-at) await-start-grace-ms))
                  {:live? true})))))

(def ^:private asides
  "The marks this process holds (`stand-aside`), by file name → the open channel its lock lives on.
   Like its starts' locks, none is ever opened again here: it is known by being in this map."
  (atom {}))

(def ^:private aside-suffix ".aside")

(defn- lease-of-mark [n] (first (str/split n #"~" 2)))

(defn- aside-marks
  "The file names of the marks live processes hold on leases that stand aside (`stand-aside`): each
   is a file `<lease>~<mark>.aside` its maker holds locked. One whose lock can be taken belongs to a
   process that is gone, and is deleted under that lock; one that cannot be tested reads as no
   mark, so its lease counts in full."
  []
  (locking lock-monitor
    (into #{}
          (keep (fn [^File f]
                  (let [n (.getName f)]
                    (when (str/ends-with? n aside-suffix)
                      (if (contains? @asides n)
                        n
                        (try
                          (with-open [ch (FileChannel/open (.toPath f) (into-array OpenOption [StandardOpenOption/WRITE]))]
                            (if (.tryLock ch) (do (delete-if-exists! f) nil) n))
                          (catch IllegalStateException _ n)
                          (catch Exception _ nil)))))))
          (.listFiles (io/file (str (*root*)))))))

(defn- with-asides
  "`recs`, each admitted start that stands aside marked `::aside` — one that `marks` names
   (`aside-marks`), and every start it is nested in, whose process waits on it."
  [recs marks]
  (let [by-id (into {} (map (juxt :id identity)) recs)
        ids   (loop [ids #{} todo (seq (map lease-of-mark marks))]
                (if-let [[id & more] todo]
                  (if (or (ids id) (nil? (by-id id)))
                    (recur ids more)
                    (recur (conj ids id) (cond->> more (:nested-in (by-id id)) (cons (:nested-in (by-id id))))))
                  ids))]
    (mapv #(cond-> % (and (ids (:id %)) (= :admitted (:state %))) (assoc ::aside true)) recs)))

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
                                     [n (subs n 0 (- (count n) (count end))) end text])))))
                    (.listFiles dir))
        judge (fn judge [[n id end text]]
                (if-let [rec (parse-description text)]
                  (if-let [r (reading-of rec now)]
                    (assoc rec ::reading r)
                    ;; A taker lets its lock go once it has named the Enclosure its work runs in
                    ;; (`contain!`): what is gone is told by the description as it stands after its
                    ;; lock was read free, and by a listing newer than that.
                    (let [again (try (slurp (record-file id end)) (catch Exception _ nil))]
                      (cond (nil? again)     nil
                            (= text again)   (do (forget-stale! id end text) nil)
                            :else            (binding [*container-call* launch/call!] (judge [n id end again])))))
                  {::unparsed n}))
        read (binding [*container-call* (memoize launch/call!)] (into [] (keep judge) files))
        recs (sort-by (juxt :arrival :id) (remove ::unparsed read))
        live (set (keep #(when (= :admitted (:state %)) (:id %)) recs))]
    {:records  (with-asides (mapv #(cond-> % (and (:nested-in %) (not (live (:nested-in %)))) (assoc :nested-in nil)) recs)
                            (aside-marks))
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
   names one; with the CPU it requested, the excess it was admitted with beyond its parent's, the
   key its dispatcher took it under and the container its taker runs in, where it has them."
  [{:keys [id kind request-bytes holder container nested-in cpu excess key host uncosted pool]}]
  (cond-> {:id id :kind kind :cost-bytes request-bytes :holder holder :nested-in nested-in}
    uncosted          (assoc :uncosted true)
    pool              (assoc :pool pool)
    container         (assoc :container container)
    host              (assoc :host host)
    (pos-int? cpu)    (assoc :cpu cpu)
    (pos-int? excess) (assoc :excess excess)
    key               (assoc :key key)))

(defn- ->waiter [{:keys [kind class arrival holder nested-in cpu uncosted pool]}]
  (cond-> {:kind kind :class class :arrival arrival :holder holder :nested-in nested-in}
    uncosted       (assoc :uncosted true)
    pool           (assoc :pool pool)
    (pos-int? cpu) (assoc :cpu cpu)))

;; ---------------------------------------------------------------------------
;; The arithmetic
;; ---------------------------------------------------------------------------

(declare allocation-tree)

(defn- used-bytes
  "`{start-id bytes}`: the memory each admitted start's work uses now, as the kernel reads its
   container — an Enclosure's own figure; for a process container of this one's container, the
   resident memory of its allocation's process tree (`allocation-tree`) — the process and its
   descendants, stopping at one started in another Enclosure, which is that Enclosure's to count,
   never this start's — each process counted only for the deepest-nested start whose tree holds
   it. A start naming no container, one whose process is another container's, or whose memory
   cannot be read, uses nothing here: it owes its whole request [admit-on-observed-headroom]."
  [leases processes]
  (let [by-id (into {} (map (juxt :id identity)) leases)
        depth (fn [rec] (loop [r rec n 0 seen #{}]
                          (let [p (:nested-in r)]
                            (if (and p (contains? by-id p) (not (seen p)))
                              (recur (by-id p) (inc n) (conj seen p))
                              n))))
        trees (keep (fn [l]
                      (when-let [pid (and (local? l) (get-in l [:container :pid]))]
                        [l (set (map :pid (allocation-tree processes pid
                                                           (set (remove nil? [(get-in l [:container :tag])])))))]))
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
   uses now (`used-bytes`), never below zero [admit-on-observed-headroom], and nothing while it
   stands aside (`stand-aside`). A start nested in
   another is an allocation of its own: its request is its own to owe, never drawn from its
   parent's. A start in a pool is not among them: its work is the pool's (`pool-owed`)."
  [records processes]
  (let [leases (filter #(and (= :admitted (:state %)) (nil? (:pool %))) records)
        used   (used-bytes leases processes)]
    (into {}
          (map (fn [{:keys [id request-bytes] ::keys [aside]}]
                 [id (if aside 0 (max 0 (- (or request-bytes 0) (get used id 0))))]))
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

(declare own-ancestry)

(defn- refuse-second-reservation!
  "Throw where this process, or one it descends from, already holds a reservation in the pool of the
   start `rec` among the live `records`: an ancestor waits for its child, so a child waiting for what
   its ancestor holds would wait for good. A reservation ends only with its process, so one waiting
   for a second keeps its first from every start ahead of it: two such processes would wait for each
   other for good. It states what all its containers may use together, once. Another container's
   pids mean nothing here (`local?`)."
  [rec records]
  (when-let [pool (:pool rec)]
    (let [line (set (own-ancestry nil))]
      (when-let [mine (some #(when (and (= :admitted (:state %)) (= pool (:pool %)) (local? %) (line (:holder %))) %)
                            records)]
        (throw (ex-info (format "process %d already holds a reservation of %d MiB until it ends: reserve what all its containers, and those of what it runs, may use together, once"
                                (:holder mine) (quot (or (:request-bytes mine) 0) 1048576))
                        {:reason :holds-already :pid (:holder mine)}))))))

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

(defn- cpu-reserved
  "The centicores the live leases reserve against a start not nested: what each still owes
   (`cpu-owed`), one that stands aside (`stand-aside`) owing nothing."
  [cap records]
  (let [aside (set (map :id (filter ::aside records)))]
    (reduce + 0 (keep (fn [[id n]] (when-not (aside id) n)) (cpu-owed cap records)))))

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

      (not-any? #(pos? (own-cpu cap %)) (remove ::aside leases)) {:admit? true :excess 0}

      :else
      (let [reserved (cpu-reserved cap records)]
        (if (<= (+ (max reserved busy) want) cap)
          {:admit? true :excess 0}
          {:admit? false
           :why (format "needs %d centicores, %d reserved and load %d of %d" want reserved busy cap)})))))

(defn- precedence
  "A waiter's place in line, smallest first: nested before not nested, whatever either's class;
   then by class, :person, :unit, :background; then earlier arrival; then, between starts that
   arrived together, by the key a dispatcher asked under — the order it asks for its own Jobs in —
   and last by id."
  [{:keys [nested-in class arrival key id]}]
  [(if nested-in 0 1) (get class-rank class (count classes)) arrival (or key "") id])

(defn- waiting-openers
  "The ids of the admitted starts among `records` that some waiting start is nested in, directly or
   through others: what each still owes stays unspent while the start it opened waits."
  [records]
  (let [by-id (into {} (map (juxt :id identity)) records)]
    (loop [ids #{} todo (keep :nested-in (filter #(= :waiting (:state %)) records))]
      (if-let [[id & more] (seq todo)]
        (if (or (ids id) (nil? (by-id id)))
          (recur ids more)
          (recur (conj ids id) (cond->> more (:nested-in (by-id id)) (cons (:nested-in (by-id id))))))
        ids))))

(defn- memory-decision
  "What waiter `rec` needs free and what is free to it, in bytes, over the live `records` and the
   host's `processes` and `available-bytes`: `{:need :free}`, :free nil where the host gives no
   reading.

   A start not nested counts what every lease owes. A nested one leaves out what the starts that
   wait on a nested start owe (`waiting-openers`), so no two openers' reservations hold each
   other's starts back forever; and while no nested start but those openers is admitted, so nothing
   an opener waits behind will end and give memory back, it needs its own request alone and not
   the headroom beside it [no-hold-and-wait]."
  [rec records processes available-bytes]
  (let [nested? (some? (:nested-in rec))
        openers (if nested? (waiting-openers records) #{})
        owed    (+ (reduce + 0 (vals (apply dissoc (outstanding records (or processes [])) openers)))
                   (pool-owed records))
        alone?  (and nested? (not-any? #(and (= :admitted (:state %)) (:nested-in %) (not (openers (:id %)))) records))]
    {:need (+ (or (:request-bytes rec) 0) (if alone? 0 (headroom)))
     :free (some-> available-bytes (- owed))}))

(defn- never-fits
  "Why a start of `kind` requesting `request-bytes` can never be admitted on a host whose memory is
   `total-bytes`, with the figures, or nil: its request and the headroom are more than all of it, so
   it would wait for ever, everything of its class behind it. nil too where the host does not say.
   One that declared its memory, and does not fit now, names `standing-bytes` too, what the clutch's
   containers that are always up take (`*read-standing*`): no start's end gives that back, so its
   request has to fit beside it. Its request is never lowered to fit; one worked out by what fits
   (`at-once`) is worked out anew when it is run again, as the words say."
  [kind request-bytes total-bytes uncosted? standing-bytes]
  (cond
    (or (nil? total-bytes) (<= (+ request-bytes (headroom) (or standing-bytes 0)) total-bytes)) nil

    standing-bytes
    (format (str "a start of kind %s declares %d MiB, %d MiB must stay free and the clutch's own containers, always up, "
                 "take %d MiB: %d MiB, but this runtime has %d MiB in all: it can never start here. Run it again: "
                 "work that is sized by what fits is then sized anew. Give the runtime more memory if it is refused again")
            (name kind) (quot request-bytes 1048576) (quot (headroom) 1048576) (quot standing-bytes 1048576)
            (quot (+ request-bytes (headroom) standing-bytes) 1048576) (quot total-bytes 1048576))

    :else
    (format "a start of kind %s requests %d MiB%s and %d MiB must stay free, but this host has %d MiB in all: it can never start here"
            (name kind) (quot request-bytes 1048576)
            (if uncosted? " (its cap: no cost of the kind is measured)" "")
            (quot (headroom) 1048576) (quot total-bytes 1048576))))

(defn- endless?
  "Whether lease `l` has no end of its own to wait for, as it said when it was taken (`:endless`):
   its end is a person's, so a start may not wait for it. Those that say so are the agent of a chat
   and of `nido work` (:agent-run), which live until the conversation is over, and a session's
   preview (:preview), which lives while someone uses it. Every other kind ends by itself: a Job's
   (its JobType's kind, a turn's agent's :agent-run and fukan's readings' :fukan among them) by its
   clocks; fukan's explorer (:explorer), which stays up too, once idle, after a day, and as soon as
   a start waits for its room; a session's bring-up (:session-start), a verb's own (`verb-kind`, or
   the kind bb.edn declares) and what `nido:admission:run` wraps with their command."
  [l]
  (true? (:endless l)))

(defn- use-unread?
  "Whether what admitted start `l`'s work uses cannot be read here, `processes` this container's:
   `used-bytes` then gives 0 for it, which says nothing. It names nothing its work runs in, or a
   process of another container's, or an Enclosure whose memory could not be read — every one, to a
   process that reaches no runtime. One that awaits an Enclosure where nothing runs yet uses
   nothing, and that is known."
  [{:keys [container awaits] ::keys [reading] :as l} processes]
  (boolean (or (:unread? reading)
               (cond
                 (:pid container)       (or (nil? processes) (not (local? l)))
                 (:enclosure container) (nil? (:used-bytes reading))
                 :else                  (or (nil? awaits) (foreign? awaits))))))

(defn- kept-out
  "What keeps waiter `w` out of the memory it needs, or nil where it would fit now: :up where it would
   not fit though every start that will end had ended and given back what it uses and owes — what
   is up keeps it out, sessions, whose memory only a person's stop frees — and :ending where it would;
   :unread where it would not on what is known, but the use of a start that will end cannot be read
   here (`use-unread?`), so that start may give back enough. A start it is nested in waits on it, so
   gives nothing back first; a chat's agent (`endless?`) is no end to wait for."
  [w records {:keys [available-bytes processes]}]
  (let [{:keys [need free]} (memory-decision w records processes available-bytes)]
    (when (and free (< free need))
      (let [leases  (filter #(= :admitted (:state %)) records)
            waiting (waiting-openers records)
            ending  (remove #(or (waiting (:id %)) (endless? %)) leases)
            used    (used-bytes leases (or processes []))
            owed    (outstanding records (or processes []))]
        (cond
          ;; A pool's starts all end by themselves; what they use is no figure of theirs.
          (<= need (reduce + (+ free (pool-owed records)) (map #(+ (get used (:id %) 0) (get owed (:id %) 0)) ending))) :ending
          (some #(use-unread? % processes) ending)                                              :unread
          :else                                                                                 :up)))))

(defn- shut-out?
  "Whether waiter `w` is known to be kept out by what is up alone (`kept-out`), so that it holds back
   none behind it that fits. Never concluded where a figure it rests on cannot be read: `w` then
   keeps the strict order."
  [w records reading]
  (= :up (kept-out w records reading)))

(defn- decide
  "Whether waiter `rec` may be admitted now, given the live `records` and a host `reading` at
   `now`: `{:admit? bool :unmeasured #{…} :why str :excess n}` — :excess, on an admission, the CPU
   a nested start takes beyond its parent's (`cpu-decision`). An unread load is named unmeasured
   only for a start that requests CPU, and an unread containers' share (:containers) only for one
   that draws on it: the one condition each waives. Waiters ahead of `rec` hold it
   back, but for one known to be kept out by what is up alone (`shut-out?`); `rec` itself so kept
   out is answered `:shut-out? true`, and one of which that cannot be told says so in `:why`."
  [rec records {:keys [available-bytes pressure processes load cores] :as reading} now]
  (let [rec        (or (some #(when (= (:id rec) (:id %)) %) records) rec)
        ahead      (->> records
                        ;; A pool's starts wait in a line of their own: one the pool has no room for
                        ;; holds back no start that runs outside it [pool-holds-whole-requests].
                        (filter #(and (= :waiting (:state %)) (= (:pool rec) (:pool %))))
                        ;; With no exception for any caller: a dispatcher's own Jobs keep the
                        ;; gate's order because each states its arrival (`admit*`).
                        (sort-by precedence)
                        (take-while #(not= (:id rec) (:id %)))
                        (remove #(shut-out? % records reading))
                        first)
        {:keys [need free]} (memory-decision rec records processes available-bytes)
        full       (pool-refusal rec records)
        cpu        (cpu-decision rec records load cores now)
        unmeasured (cond-> #{}
                     (nil? available-bytes) (conj :memory)
                     (nil? pressure)        (conj :pressure)
                     (and (nil? load) (pos-int? (:cpu rec))) (conj :load)
                     (and (:pool rec) (:unread? (*read-pool* (:pool rec)))) (conj :containers))]
    (cond
      ahead
      {:admit? false :why (str "behind " (name (:kind ahead)) " (pid " (:holder ahead) ")")}

      full {:admit? false :why full}

      (and pressure (> pressure pressure-threshold))
      {:admit? false :why (format "memory pressure %.2f above %.2f" pressure pressure-threshold)}

      (and free (< free need))
      (let [by   (kept-out rec records reading)
            out? (= :up by)]
        (cond-> {:admit? false
                 :why (str (format "needs %d MiB, %d MiB free of what leases owe" (quot need 1048576) (quot free 1048576))
                           (when (:uncosted rec) (str " (no cost of kind " (name (:kind rec)) " is measured, so it asks for its whole cap)"))
                           (case by
                             :up     "; what is running and will end holds too little of the rest: a session has to be stopped"
                             :unread "; what some running work uses cannot be read from here, so whether its end is enough or a session has to be stopped is not known"
                             nil))}
          out? (assoc :shut-out? true)))

      (not (:admit? cpu)) {:admit? false :why (:why cpu)}

      :else {:admit? true :unmeasured unmeasured :excess (:excess cpu)})))

(defn- choices
  "Every way to take `n` of `xs`, those of its earlier members first."
  [n xs]
  (cond (zero? n)   [()]
        (empty? xs) nil
        :else       (lazy-cat (map #(cons (first xs) %) (choices (dec n) (rest xs))) (choices n (rest xs)))))

(defn- wants
  "The ids of the leases whose work, ended, would let waiter `rec` in now: none where it is
   admitted, waits behind another, or is held on memory pressure; else, among the starts of
   `yielding-kinds` held for `yield-after-ms`, the fewest that together are enough, the oldest of
   as few — and none where all of them are not, so nothing is ended for a start
   it would not let in. A start of a yielding kind wants none."
  [rec records {:keys [available-bytes processes] :as reading} now]
  (let [offered (->> records
                     (filter #(and (= :admitted (:state %)) (yielding-kinds (:kind %)) (:admitted-at %)
                                   (<= yield-after-ms (- now (:admitted-at %)))))
                     (sort-by (juxt :arrival :id)))
        used    (delay (used-bytes (filter #(= :admitted (:state %)) records) (or processes [])))
        in?     (fn [gone]
                  (let [ids (set (map :id gone))]
                    (:admit? (decide rec (remove #(ids (:id %)) records)
                                     (cond-> reading
                                       available-bytes (update :available-bytes + (reduce + 0 (map #(get @used % 0) ids))))
                                     now))))]
    (if (or (empty? offered) (yielding-kinds (:kind rec)) (in? []) (not (in? offered)))
      []
      (mapv :id (some #(when (in? %) %) (mapcat #(choices % offered) (range 1 (inc (count offered)))))))))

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
      (binding [*in-gate* true] (f)))))

;; ---------------------------------------------------------------------------
;; Nesting
;; ---------------------------------------------------------------------------

(defn- ^:dynamic *inherited-lease*
  "The lease this process was started inside of, as its environment names it, or nil."
  []
  (System/getenv lease-env))

(defn- ^:dynamic *own-cgroup*
  "The cgroup this process runs in, as /proc/self/cgroup names it, or nil where the host will not
   say."
  []
  (try (some->> (String. (Files/readAllBytes (.toPath (io/file "/proc/self/cgroup"))) "UTF-8")
                (re-find #"(?m)^0::(.*)$") second str/trim not-empty)
       (catch Exception _ nil)))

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

(defn- containment
  "How deep inside the live lease `lease`'s allocation this process is, or nil where it is not —
   smaller is further in. Membership is the allocation's own boundary, never ancestry alone
   [nested-work-runs-on-its-allocation]: a process started in an Enclosure of its own (a Job, a
   session) is outside the allocation of the process that started it.

   The allocation is the lease's container, else the Enclosure it awaits (`contain!`): a Job's
   Attempt is running there before its container is named, and what it starts is inside it then
   as after. Membership follows how that container holds its processes:

   - an Enclosure: where this process's Enclosure tag (`tag`) is its id — every process of a Job's
     container carries it — or, on a host with no cgroups, where its environment names the lease
     (`env`) and it carries no tag;
   - a process of this one's container: where `cg` is beneath that process's cgroup and this
     process descends from it (`chain`) or its environment names the lease, or, with no cgroups,
     where its environment names it — never where it carries a tag other than the one that process
     ran under (:tag);
   - a process of another container: where its environment names the lease.

   A lease naming no container and awaiting none holds what its environment names it to, and
   nothing else."
  [lease cg chain tag env]
  (let [{:keys [enclosure pid] ctag :tag :as c} (or (:container lease) (:awaits lease))
        enclosure (some-> enclosure str)
        named?    (and env (= env (:id lease)))
        own-tag?  (or (nil? tag) (= tag ctag))
        depth     (fn [] (first (keep-indexed (fn [i p] (when (= p pid) i)) chain)))]
    (cond
      (nil? c)   (when named? [0 0])
      enclosure  (cond
                   (= tag enclosure)                [0 0]
                   (and (not cg) named? (nil? tag)) [0 0])
      (and pid (not (local? lease))) (when (and named? own-tag?) [0 0])
      pid        (when own-tag?
                   (if cg
                     (let [pcg (*cgroup-of* pid)
                           d   (depth)]
                       (when (and pcg (beneath? cg pcg) (or named? d))
                         [(if named? 0 d) (- (count pcg))]))
                     (when named? [0 0]))))))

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
          chain (if (and cg (some #(get-in % [:container :pid]) leases))
                  (ancestry (:processes (*read-host*)))
                  [(self-pid)])]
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
   (`containing`) — it carries the allocation's Enclosure tag, or descends from the process that
   is its container; a process started in an Enclosure of its own is inside none of its
   starter's, whatever its environment or ancestry say. A lease one of its threads merely holds makes no process inside it: a
   light process, a long-running service among them, admits each start it makes on its own."
  []
  (let [leases (filter #(= :admitted (:state %)) (read-records))
        ids    (set (map :id leases))]
    (or (some-> @entered ids)
        (containing leases))))

(defn- own-ancestry
  "This process and its ancestors, nearest first: as the host's `processes` say (`ancestry`), or as
   the JVM reads them where the host gives no process table."
  [processes]
  (if processes
    (ancestry processes)
    (loop [p (java.lang.ProcessHandle/current) seen []]
      (let [up (when p (.orElse (.parent ^java.lang.ProcessHandle p) nil))
            seen (cond-> seen p (conj (.pid ^java.lang.ProcessHandle p)))]
        (if (and up (not (some #{(.pid ^java.lang.ProcessHandle up)} seen))) (recur up seen) seen)))))

(defn- nested-claim
  "`id` when it names a live lease that this process or one of its ancestors is shown to be inside —
   a start made here is then inside it — else nil: a claimed nesting is never taken at its word,
   whichever container its lease was described in. Shown means: adopted here (`keyed`) from a
   dispatcher before this one; or, for a lease of this container, taken by this process or an
   ancestor, whose container process or Enclosure's member is one; or this process runs in the
   lease's cgroup or Enclosure, or was started under it as its environment says (`containment`).
   A lease of another container's is shown by `containment` alone: its pids mean nothing here.
   A pool's start holds and covers no process."
  [id]
  (when-let [lease (and id (some #(when (and (= :admitted (:state %)) (nil? (:pool %)) (= id (:id %))) %) (read-records)))]
    (when (or (contains? @adopted id)
              (let [chain  (own-ancestry (:processes (*read-host*)))
                    inside (when (local? lease)
                             (into #{(:holder lease)}
                                   (concat (some-> (get-in lease [:container :pid]) vector)
                                           (get-in lease [::reading :members]))))]
                (or (some #(contains? inside %) chain)
                    (containment lease (*own-cgroup*) chain (*own-tag*) (*inherited-lease*)))))
      id)))

;; ---------------------------------------------------------------------------
;; The admission log
;; ---------------------------------------------------------------------------

(defn- ^:dynamic *own-unit*
  "The unit this process runs in as Metrology names it: its container (`*own-host*`), nil outside
   nido's runtime."
  []
  (*own-host*))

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
   :holder :unit :class :nested?}, with :cost-bytes, :cpu, :excess and :unmeasured where the admission had them. :unit is the container the admitting process ran in, nil outside
   nido's runtime. A line that does not parse is left out — the log is a reading's input,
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

(defn- new-id
  "An id no other start takes, whatever container it is taken in: pids repeat from one container to
   the next, and the gate is one directory for all of them."
  []
  (format "%d-%d-%d-%s" (self-pid) (System/currentTimeMillis) (swap! arrivals inc)
          (subs (str/replace (str (java.util.UUID/randomUUID)) "-" "") 0 16)))

(def ^:private uncosted-said
  "The kinds this process has said have no measured cost."
  (atom #{}))

(defn- warn-uncosted!
  "Say on stderr, once in this process, that `kind` has no measured cost and what it asks for."
  [kind bytes]
  (when-not (contains? (first (swap-vals! uncosted-said conj kind)) kind)
    (binding [*out* *err*]
      (println (str "nido admission: no cost of kind " (name kind) " is measured, so each start of it asks for its cap, "
                    (quot bytes 1048576) " MiB — measure it with bb nido:bench:costs")))))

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
                                         [:cap-bytes {:optional true} :int] [:request-bytes {:optional true} :int]
                                         [:container {:optional true} :any] [:key {:optional true} :string]
                                         [:endless? {:optional true} :boolean]]]
                       :Lease]}
  admit!
  "Wait until a start of `kind` is admitted, then return its lease. Its cost is the kind's entry in
   the cost table, or, for a kind the table lacks, `:cap-bytes` — the memory cap of the allocation
   it will run in — else the cap the Enclosure port places a :job allocation under
   (`job-cap-bytes`), said once on stderr; no start is refused for want of a measurement. One whose
   caller knows what it takes says so, `:request-bytes`, in place of all three. One whose
   request the host could never cover throws at once, with the figures (`never-fits`).

   `:class` — :person, :unit or :background, else `own-class` — orders this start among the
   waiters [order-is-class-then-arrival]: a start made inside a leased process is nested in that
   lease and waits ahead of every start that is not, whatever class either was stated in. `:cpu`, centicores, is the CPU it requests; none, it is
   never held on CPU. `:on-wait`, called once with the reason a start is first
   held, lets a caller say what it is waiting for rather than appear to hang. `:endless? true` says
   the start has no end of its own, a chat's agent: none waits for its end (`endless?`)."
  [kind opts]
  ;; Under a lock, a wait would hold it: the lease is taken before the lock (`with-lease`).
  (when (locked?) (refuse-under-lock! kind))
  (admit* kind opts true))

(defn ^{:malli/schema [:=> [:cat :keyword [:map [:class {:optional true} [:enum :person :unit :background]] [:cpu {:optional true} :int]
                                         [:cap-bytes {:optional true} :int] [:request-bytes {:optional true} :int]
                                         [:container {:optional true} :any] [:key {:optional true} :string]]]
                       [:or :Lease [:map [:starved :string] [:never-fits {:optional true} :string]
                                    [:shut-out? {:optional true} :boolean]]]]}
  try-admit!
  "A start of `kind` admitted now, or not at all: its lease when the gate admits it at once —
   every waiter ahead of it, the leases' debts and the host's pressure read as `admit!` reads
   them — else `{:starved why}`, nothing waited for; with `:never-fits`, the same words, where the
   host could never cover its request — for one that declares it, `:request-bytes`, beside what the
   clutch's always-on containers take (`never-fits`) — and then it keeps no place; with `:shut-out? true` where only
   what is up keeps it out, so that it holds back no start behind it that fits. A refused start that names a `:key` keeps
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

(defn- allocation-tree
  "The processes of `procs` in the allocation whose container is process `root`: `root` and every
   descendant carrying no Enclosure tag or one of `tags` (the one its container ran under),
   stopping at one carrying another's, with all under it — a Job or a session started from inside
   it runs in its own [nested-work-runs-on-its-allocation]."
  [procs root tags]
  (let [kids  (group-by :ppid procs)
        mine? #(or (nil? (:tag %)) (contains? tags (:tag %)))
        roots (filterv #(= root (:pid %)) procs)]
    (loop [found roots seen (set (map :pid roots)) frontier (mapv :pid roots)]
      (if-let [p (peek frontier)]
        (let [new (->> (get kids p) (filter mine?) (remove #(seen (:pid %))))]
          (recur (into found new) (into seen (map :pid new)) (into (pop frontier) (map :pid new))))
        found))))

(defn- ^:dynamic *own-allocation!*
  "Make this running process an allocation of its own, before it waits, and answer the container
   its description names: this process itself, `{:pid :start}` — with the Enclosure tag it was
   started under, where it carries one, so a helper started in another Enclosure is told from one
   of its own. Everything it starts in its container is inside the allocation; what it starts in
   a container of its own (a Job) is that container's [nested-work-runs-on-its-allocation]. The
   runtime caps the container it runs in; no cap of its own is placed on the allocation."
  [_owner]
  (cond-> {:pid (self-pid) :start (process-start (self-pid))}
    (*own-tag*) (assoc :tag (*own-tag*))))

(defn ^{:malli/schema [:=> [:cat [:map [:kind :keyword] [:id :string]]] :any]}
  wrapper-container!
  "The container a wrapper (`nido:admission:run`) that runs inside no allocation admits its start
   in, made before it waits: an allocation of its own for `owner` (`*own-allocation!*`) — the
   wrapper itself, every helper it starts inside it. A wrapper started inside a :session
   Enclosure — a Session's chat, which is Session work and never a Job [session-enclosure] — is
   therefore neither moved nor re-tagged: it stays in its Session's container, uncapped as that
   container is, carrying its Session's tag, and the Session's down ends it. Work a chat starts
   that needs a cap is a Job of its own, admitted and capped where it is opened."
  [owner]
  (*own-allocation!* owner))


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
   nothing releases it but the process's own end, however it comes. `:class`, `:cap-bytes` and `:on-wait` are `admit!`'s.

   Otherwise it fails before admitting anything, naming why — the process could not be made an
   allocation, its request can never fit (`never-fits`), or its description could not be written or
   the gate's lock taken — and leaves
   nothing behind [one-description-parse]."
  [kind {:keys [owner class cap-bytes on-wait]}]
  (if (allocation)
    :inside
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
                         (catch Throwable t
                           (throw (why (if (:never-fits (ex-data t))
                                         "no wait would let it in"
                                         "its description could not be written or the gate's lock taken")
                                       t))))]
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
  [kind {:keys [class on-wait nested-in nest? cpu cap-bytes container key arrival request-bytes endless? pool]} wait?]
  (let [;; What a start that stood aside still asks for (`readmit!`), else its kind's peak.
        measured (or request-bytes (:peak-bytes (get (*read-cost-table*) kind)))
        cost (or measured
                 (when (pos-int? cap-bytes) cap-bytes)
                 (job-cap-bytes))
        ;; A dispatcher's Job that declared its memory; `readmit!`, which waits, was admitted once.
        declared? (and request-bytes (not wait?))
        host0 (*read-host*)
        ;; `:nest? false`: nested only in the lease `:nested-in` names, never in one this thread or
        ;; process happens to hold — a dispatcher admitting independent Jobs.
        nest (nested-claim (or nested-in (when-not (false? nest?) (enclosing))))
        ;; What fits now is never called impossible, whatever the clutch's own containers read as:
        ;; asked as the start itself is, waiting on what it is nested in, whose debt is then left out.
        fits? (when declared?
                (let [rec {:id ::asking :state :waiting :request-bytes cost :nested-in nest}
                      {:keys [need free]} (memory-decision rec (conj (read-records) rec)
                                                           (:processes host0) (:available-bytes host0))]
                  (or (nil? free) (<= need free))))
        never (never-fits kind cost (:total-bytes host0) (nil? measured) (when (and declared? (not fits?)) (*read-standing*)))
        class (if (class-rank class) class (own-class))
        ;; A refused try under a key keeps its place in line; its next try takes that place up.
        keep? (and (not wait?) (string? key))]
    (when (nil? measured) (warn-uncosted! kind cost))
    ;; Everything a start holds is taken inside `acquiring`, from its description on: a start that
    ;; gives up — interrupted, or failing anywhere — leaves none of it behind.
    (cond
     (and never wait?) (throw (ex-info (str "nido admission: " never) {:kind kind :never-fits never}))
     never             {:starved never :never-fits never}
     :else (acquiring
     (fn [hold!]
       (.mkdirs (io/file (str (*root*))))
       (let [rec (hold! #(with-gate*
                           (fn []
                             (drop-forgotten-locks!)
                             (drop-leftovers!)
                             (let [now    (System/currentTimeMillis)
                                   ;; A place this process keeps, whose lock it holds.
                                   before (when keep?
                                            (some (fn [r] (when (and (= :waiting (:state r)) (= key (:key r))
                                                                     (contains? @locks (:id r)))
                                                            r))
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
                                         (nil? measured) (assoc :uncosted true)
                                         (true? endless?) (assoc :endless true)
                                         (pos-int? cpu)  (assoc :cpu cpu)
                                         pool            (assoc :pool pool)
                                         key             (assoc :key key)
                                         (*own-host*)    (assoc :host (*own-host*))
                                         (map? container)    (assoc :container container
                                                                    :contained-at (System/currentTimeMillis)))]
                               ;; Its lock before its description: no reader sees one whose lock is
                               ;; not held yet. What fails here leaves neither behind.
                               (try (when-not (claim-lock! (:id rec))
                                      (throw (ex-info (str "another process holds the lock of start " (:id rec)) {:id (:id rec)})))
                                    (write-record! rec)
                                    (catch Throwable t (forget! (:id rec)) (throw t)))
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
                             {:keys [admit? unmeasured why excess shut-out?]} (decide rec records host now)]
                         ;; At every look, not only as it asks: another thread's may be admitted, and the
                         ;; pool's limit first be readable, or be lowered, while this waits.
                         (refuse-second-reservation! rec records)
                         (refuse-never-fits! rec)
                         (if admit?
                           (let [admitted (cond-> (-> rec (assoc :state :admitted :admitted-at now) (dissoc :asked-at :wants))
                                            (:container rec)  (assoc :contained-at now)
                                            (pos-int? excess) (assoc :excess excess))]
                             (claim-lock! id)
                             (write-record! admitted)
                             (log-admission! admitted now unmeasured)
                             {:lease (->lease admitted) :unmeasured unmeasured})
                           (let [mine   (some #(when (= id (:id %)) %) records)
                                 wanted (wants rec records host now)]
                             ;; Said on its description, where whoever owns that work reads it.
                             (when (and mine (not= wanted (vec (:wants mine))))
                               (write-record! (assoc mine :wants wanted)))
                             {:why why :shut-out? shut-out?})))))]
             (cond
               (:lease r)
               (do (warn-unmeasured! kind (:unmeasured r)) (:lease r))

               (not wait?)
               (do (swap! held dissoc id)
                   (when-not keep? (forget! id))
                   (cond-> {:starved (:why r)}
                     (:shut-out? r) (assoc :shut-out? true)))

               :else
               (do (when (and on-wait (not told?)) (on-wait (:why r)))
                   (Thread/sleep (long poll-ms))
                   (recur true)))))))))))

(defn ^{:malli/schema [:=> [:cat :Lease :Container] [:maybe :Lease]]}
  contain!
  "Name the container `lease`'s work lives in — the Enclosure a dispatcher's Job runs in, once a
   process runs in it: name none before its first, which an empty container would read as ended.
   From then on the lease holds exactly while that container has a process, whatever becomes of
   the process that took it: it outlives a dispatcher that stops, and ends when its work does.
   What the container uses is netted off what the lease still owes. Answers nil, naming nothing,
   where the lease holds no longer.

   An Enclosure handed `:awaiting? true` — the one a Job's Attempt is recorded to run in, before
   its process can start — is named as awaited instead: the lease still names no container, and
   holds while the process that took it lives or that Enclosure has a process, so work that starts
   there before it is named is never read as ended for want of its name — and, for
   `await-start-grace-ms`, while that Enclosure is still empty. A lease adopted from a
   dispatcher that is gone (`keyed`) is taken over: this process holds it from then on as its
   taker. A lease that no longer holds throws rather than await anything."
  [lease container]
  (if (:awaiting? container)
    (let [awaits (dissoc container :awaiting?)]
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
                               (claim-lock! (:id rec))
                               (-> (assoc :holder (self-pid) :holder-start (process-start (self-pid)))
                                   (cond-> (*own-host*) (assoc :host (*own-host*))))))))))
      lease)
    (with-gate*
      (fn []
        (when-let [rec (some #(when (= (:id lease) (:id %)) %) (read-records))]
          (write-record! (-> rec
                             (dissoc :awaits :awaited-at :began-at)
                             (assoc :container container :contained-at (System/currentTimeMillis))))
          ;; Its life is the Enclosure's from here on.
          (when (:enclosure container) (drop-lock! (:id rec)))
          (assoc lease :container container))))))

(defn ^{:malli/schema [:=> [:cat :string] :nil]}
  began!
  "Say that an Attempt's process was started in Enclosure `enclosure-id`: every lease that awaits
   that Enclosure (`contain!`) and names no container yet holds from now on only while the
   Enclosure has a process, and for `await-start-grace-ms` while it is still empty, never for its
   taker's sake, so work that runs and ends before the Enclosure is named as its container holds
   nothing past that [held-is-read-off-the-kernel]. A lease that awaits no such Enclosure is left
   as it is."
  [enclosure-id]
  (with-gate*
    (fn []
      (doseq [rec (read-records)
              :when (and (nil? (:container rec)) (= enclosure-id (get-in rec [:awaits :enclosure])))]
        (write-record! (assoc rec :began-at (System/currentTimeMillis))))))
  nil)

(defn- readmit!
  "End the standing aside mark `n` says, with `unmark!`, once the gate has room for what its lease and
   every start that one is nested in would then owe. They ask for it as a start does: in line, in
   the lease's kind, class and arrival, nested in nothing, owing nothing meanwhile. The start that
   held that room is withdrawn, and the mark with it, under the one gate lock, so no reader counts
   the room twice or not at all. What no host could ever have free beside the headroom is asked for
   as all that one could: they were admitted here once. What owes CPU and no memory asks for a byte
   of it: a description states what its start requests, which is never nothing."
  [n unmark! on-wait]
  (let [id    (lease-of-mark n)
        recs  (read-records)
        bare  (mapv #(dissoc % ::aside) recs)
        still (set (map :id (filter ::aside (with-asides bare (disj (aside-marks) n)))))
        back  (into #{} (comp (filter ::aside) (map :id) (remove still)) recs)
        host  (*read-host*)
        owed  (reduce + 0 (vals (select-keys (outstanding bare (or (:processes host) [])) back)))
        cpu   (reduce + 0 (vals (select-keys (cpu-owed (cpu-capacity (:cores host)) bare) back)))
        most  (some-> (:total-bytes host) (- (headroom)) (max 0))
        lease (some #(when (= id (:id %)) %) recs)]
    (if (or (nil? lease) (= 0 owed cpu))
      (unmark!)
      (let [room (admit* (:kind lease)
                         {:class (:class lease) :arrival (:arrival lease) :nest? false :on-wait on-wait
                          :request-bytes (max 1 (cond-> owed most (min most))) :cpu cpu}
                         true)]
        (with-gate* (fn []
                      (try (unmark!)
                           (finally (swap! held dissoc (:id room))
                                    (forget! (:id room))))))))
    nil))

(defn ^{:malli/schema [:=> [:cat fn?] :any]}
  stand-aside
  "Call `(f resume!)` while the allocation this process runs in (`allocation`) stands aside: it, and
   every start it is nested in, owes the gate nothing of what it has not used, since `f` waits for
   something a start behind it at the gate may have to end first — the machine's test slot, a Job
   that waits its turn [no-hold-and-wait]. `(resume!)`, once what `f` waited for is had, returns
   once the gate has admitted them again for what they then owe (`readmit!`): another start may
   have been let into that room meanwhile. `f`'s end without it makes them owe again at once, and so
   does the process's own, whatever kills it. In a process inside no allocation, only `f` is called."
  [f]
  (if-let [lease (allocation)]
    (let [n    (str lease "~" (new-id) aside-suffix)
          at   (file (*root*) n)
          ;; A reader that finds the file before its lock is taken deletes it: made again then.
          make (fn []
                 (locking lock-monitor
                   (loop []
                     (let [ch (open-channel at)]
                       (try (.lock ch) (catch Throwable t (.close ch) (throw t)))
                       (if (.exists at)
                         (swap! asides assoc n ch)
                         (do (.close ch) (recur)))))))
          unmark! (fn []
                    (locking lock-monitor
                      (when-let [^FileChannel ch (get @asides n)]
                        (swap! asides dissoc n)
                        (try (delete-if-exists! at) (finally (.close ch))))
                      nil))
          said    (fn [why]
                    (binding [*out* *err*]
                      (println (str "nido admission: what this one waited for is had; waiting for room again (" why ")"))
                      (flush)))]
      (make)
      (try (f (fn [] (when (contains? @asides n) (readmit! n unmark! said)) nil))
           (finally (unmark!))))
    (f (fn [] nil))))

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

(defn ^{:malli/schema [:=> [:cat :string] :boolean]}
  room-wanted?
  "Whether a start waiting now wants the room of the work in Enclosure `enclosure-id`: its lease is
   of a kind that gives its room up (`yielding-kinds`) and the gate found that ending it would let
   the first waiter in (`wants`). What the process that owns that work ends it on; admission ends
   nothing itself [never-kills-to-make-room]."
  [enclosure-id]
  (let [records (read-records)
        wanted  (set (mapcat :wants (filter #(= :waiting (:state %)) records)))]
    (boolean (some #(and (wanted (:id %))
                         (= enclosure-id (or (get-in % [:container :enclosure]) (get-in % [:awaits :enclosure]))))
                   records))))

(defn ^{:malli/schema [:=> [:cat :Lease] :nil]}
  release!
  "Withdraw `lease` where it names no container: its description is deleted. One naming a
   container — an Enclosure or a wrapper process — is left to the kernel: it holds while
   its container has a process and is stale once it has none, so a start's end is never written,
   only read. One that awaits an Enclosure (`contain!`) which has a process now names it, and is
   left to the kernel so; one whose awaited Enclosure has none is withdrawn."
  [lease]
  (let [id  (:id lease)
        rec (some #(when (= id (:id %)) %) (read-records))
        c   (or (:container rec) (:container lease))]
    (swap! held dissoc id)
    (swap! adopted disj id)
    (if c
      (when (:enclosure c) (drop-lock! id))
      (if (and (:awaits rec) (:live? (*read-container* (:awaits rec))))
        (with-gate*
          (fn []
            (when-let [rec (some #(when (= id (:id %)) %) (read-records))]
              (write-record! (-> rec
                                 (dissoc :awaits :awaited-at :began-at)
                                 (assoc :container (:awaits rec) :contained-at (System/currentTimeMillis))))
              (drop-lock! id))))
        (forget! id)))
    nil))

(def ^:private beyond-any-host-bytes
  "More memory than any host has: 1 EiB. A request above it never fits, whether or not the
   containers' limit can be read, and one within it can be summed with others as a long."
  (bit-shift-left 1 60))

(defn ^{:malli/schema [:=> [:cat [:map [:memory-bytes :int]
                               [:class {:optional true} [:enum :person :unit :background]]
                               [:on-wait {:optional true} fn?]]]
                       :Lease]}
  reserve-container!
  "Wait until the machine's containers have room for what this process runs in them, which may use
   `:memory-bytes` together, then return its lease, held while this process lives, by the lock every
   start's taker holds [held-is-read-off-the-kernel]. The request is what the caller states, the
   memory limit it gives the container [request-is-the-kinds-peak]. It is asked for inside an
   allocation too, and nested in none: a container is the daemon's child, so it runs on no
   allocation of its starter's [pool-holds-whole-requests]. While it waits, the allocation it is asked
   for in stands aside (`stand-aside`), so no two hold back each other's containers by what neither
   has used [no-hold-and-wait].

   Throws, admitting nothing, where none would end well: this process, or one it descends from,
   already holds a reservation — it asks once, for all the containers it runs — or the request is over
   the limit all containers share, as it asks or as that limit reads at any look while it waits, or
   over what this host, or any, has."
  [{:keys [memory-bytes class on-wait]}]
  ;; Before its size is judged: a process that holds one is told so, whatever it asks for, since
  ;; no size would be admitted.
  (refuse-second-reservation! {:pool container-pool} (read-records))
  (when (> memory-bytes beyond-any-host-bytes)
    (throw (ex-info "a container of that size can never fit: it is more memory than any machine has"
                    {:reason :never-fits :memory-bytes memory-bytes})))
  (refuse-never-fits! {:pool container-pool :request-bytes memory-bytes})
  (when (locked?) (refuse-under-lock! :container))
  (stand-aside
   (fn [_]
     (admit* :container {:class class :on-wait on-wait :nest? false :request-bytes memory-bytes :pool container-pool} true))))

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
                              [:endless? {:optional true} :boolean]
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
   asked to stop, before it kills what lives on of it, instead of `wrapper-end-grace-ms`. `:endless? true`
   is `admit!`'s, said on the lease: what launches a chat's agent states it.

   While the command waits, the file `NIDO_ADMISSION_WAIT_FILE` names in the environment, when it
   names one, exists; the command does not inherit the variable."
  ([kind argv] (wrap-command kind argv {}))
  ([kind argv {:keys [nest? end-grace-ms class endless?] :or {nest? true}}]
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
                   (when (true? endless?) [":endless" "true"])
                   ["--"] argv)))))

(defn- ^:dynamic *read-sessions*
  "The clutch's sessions that run, by name, sorted, as its runtime lists their containers; nil where
   they could not be listed."
  []
  (try (when (container/runtime?)
         (let [r (launch/call! ["docker" "ps" "--filter" "label=nido.role=session" "--format" "{{.Label \"nido.session\"}}"]
                               {:timeout-ms 10000})]
           (when (= 0 (:exit r)) (vec (sort (remove str/blank? (str/split-lines (str (:out r)))))))))
       (catch Exception _ nil)))

(defn ^{:malli/schema [:=> [:cat [:map [:cores {:optional true} [:maybe :int]] [:bytes {:optional true} [:maybe :int]]
                                  [:cap {:optional true} [:maybe :int]]]]
                       [:map [:count :int] [:bytes {:optional true} :int] [:line :string]]]}
  at-once
  "How many parts of one piece of work this host holds side by side now, `:count`, at least one:
   the largest, which may take `:cap` bytes, and as many ordinary ones of `:bytes` as fit beside it,
   never more than there are `:cores` cores for each. The memory is the gate's own reading — what is
   available and no live start still owes, less the headroom — so what is told to run is what a start
   that asks for `:bytes` of the answer, all of them together, is admitted with. A cap is never
   lowered to fit: where this host cannot hold it the answer is one part at its cap, which the gate
   then refuses (`try-admit!`). What the clutch's own containers, always up, take (`*read-standing*`)
   is never room for any, as the gate has it: more than one part is told only where all of them fit
   now, which the gate never calls impossible (`never-fits`). The count can be lower than what would be
   admitted, never higher at the same readings: a process that reaches no runtime cannot read what
   running work uses, and counts its whole request beside it. A share left out bounds nothing: no `:cap`, every part is
   an ordinary one; no `:bytes`, every part may take the cap; neither that nor `:cores`, one part. A
   whole memory that cannot be read allows one, and so does a `*read-standing*` never read. `:line` says what it came from."
  [{:keys [cores bytes cap]}]
  (let [host   (*read-host*)
        gib    (fn [b] (format "%.1f GiB" (/ (double b) 1073741824)))
        standing (*read-standing*)
        whole  (when standing (some-> (:total-bytes host) (- (headroom) standing)))
        cap    (or cap bytes)
        each   (or bytes (when cores cap))
        free   (some-> (:free (memory-decision {} (read-records) (:processes host) (:available-bytes host)))
                       (- (headroom)))
        by-cores  (when cores (quot (:cores host) cores))
        by-memory (when each
                    (if whole (inc (quot (max 0 (- (min whole (or free whole)) cap)) each)) 1))
        n (max 1 (apply min (or (seq (remove nil? [by-cores by-memory])) [1])))]
    (cond-> {:count n
             :line  (str/join ", "
                              (remove nil? [(when cores (str (:cores host) " cores hold " by-cores " of " cores))
                                            (when each
                                              (if whole
                                                (str (gib (:total-bytes host)) " less " (gib (headroom)) " held back"
                                                     (when (pos? standing) (str " and " (gib standing) " the clutch's own containers take"))
                                                     (when free (str ", " (gib (max 0 free)) " of it free now,"))
                                                     (if (< whole cap)
                                                       (str " do not hold one of " (gib cap))
                                                       (str " hold one of " (gib cap) " and " (dec by-memory) " of " (gib each))))
                                                "the memory could not be read"))]))}
      cap (assoc :bytes (+ cap (* (dec n) (or each 0)))))))

(defn ^{:malli/schema [:=> [:cat] :GateStatus]}
  status
  "The gate now: measured, carrying every reading, or unmeasured, naming the readings it could not
   take — :containers among them, where this host's containers share a cgroup whose limit or use
   cannot be read; its CPU — :capacity, :load (the CPU busy in centicores as the gate reads it — the
   1-minute load — nil unread) and :reserved,
   what the live leases reserve (`cpu-owed`), all in centicores; with every live lease and every
   waiter, the waiters in the order they will be admitted; and `:unparsed`, the description files
   that do not parse, where there are any — read as no start, so a person can see and remove them —
   and `:untested`, the ids of the starts read as held only because their lock cannot be tested.
   Each waiter says `:why` it waits, where it does, and one that only what is up keeps out
   (`shut-out?`) names the clutch's sessions that run, `:sessions`, where they could be listed."
  []
  (let [{:keys [available-bytes pressure load cores] :as reading} (*read-host*)
        now (System/currentTimeMillis)
        sessions (delay (*read-sessions*))
        {:keys [records unparsed]} (read-descriptions)
        cap        (cpu-capacity cores)
        unmeasured (cond-> #{}
                     (nil? available-bytes) (conj :memory)
                     (nil? pressure)        (conj :pressure)
                     (nil? load)            (conj :load)
                     (:unread? (*read-pool* container-pool)) (conj :containers))]
    (cond-> {:measured?       (empty? unmeasured)
             :pressure        pressure
             :available-bytes available-bytes
             :cpu             {:capacity cap
                               :load     (when load (long (Math/ceil (* 100 (double load)))))
                               :reserved (cpu-reserved cap records)}
             :leases          (mapv ->lease (filter #(= :admitted (:state %)) records))
             :waiters         (mapv (fn [w]
                                      (let [{:keys [why shut-out?]} (decide w records reading now)]
                                        (cond-> (->waiter w)
                                          why                         (assoc :why why)
                                          (and shut-out? @sessions) (assoc :sessions @sessions))))
                                    (sort-by precedence (filter #(= :waiting (:state %)) records)))}
      (seq unmeasured) (assoc :unmeasured unmeasured)
      (seq unparsed)   (assoc :unparsed unparsed)
      (some #(get-in % [::reading :untested?]) records)
      (assoc :untested (into [] (comp (filter #(get-in % [::reading :untested?])) (map :id)) records)))))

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
   intake host, the dashboard, the TUI and the desk. Each is light: it is not
   admitted itself [bypass-is-closed]. What a service's command line names in its arguments makes
   no process a service."
  [[:core      #(or (= "nido.core.release" (:main (clojure-main %))) (= "nido:core:start" (bb-task %)))]
   [:intake    #(= "nido:intake:run" (bb-task %))]
   [:dashboard #(= "nido:ui" (bb-task %))]
   [:tui       #(= "nido:tui" (bb-task %))]
   [:desk      #(= "nido:desk" (bb-task %))]])

(def ^:private launcher-forms
  "The commands a declared launcher starts work of a named kind as, each a predicate of the command
   line's words — an agent's CLI (an agent turn, a judge, a review or design run's agent), a fukan
   reading — besides every nido verb bb.edn does not declare light (`heavy-verbs`): what the census
   counts where one runs outside every allocation [bypass-is-closed-unadmitted-reading]. A tool
   call (git, jj, rg, ps, docker and the like) matches none, whatever its arguments name, and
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
  "Every process of this container as `[{:pid :ppid :pgid :started :command :tag :lease}]` — when
   it started, as ps prints it (`lstart`, to the second: with the pid, what tells one process from
   a later one reusing its pid), its own command line, the Enclosure id and the lease id its
   environment carries where ps shows them — or nil where ps did not answer.
   Two listings joined by pid: the command is read without the environment, so a variable's value
   is never read as a command."
  []
  (try
    (let [cmds (launch/sh! {:timeout-ms 15000} "ps" "axww" "-o" "pid=,ppid=,pgid=,lstart=,command=")
          envs (launch/sh! {:timeout-ms 15000} "ps" "axwwe" "-o" "pid=,command=")]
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

(defn- ^:dynamic *read-live-jobs*
  "The ids of the Job Enclosures that run now — the containers the runtime holds for the clutch's
   Jobs (`enclosure/live`) — or nil where they could not be listed."
  []
  (try (some-> (enclosure/live launch/call!) :live set) (catch Exception _ nil)))

(defn- services-in
  "Which of `procs` are nido's long-running services: pid → its service (`service-forms`)."
  [procs]
  (into {} (keep (fn [{:keys [pid command]}]
                   (let [argv (argv-of command)]
                     (some (fn [[k form?]] (when (form? argv) [pid k])) service-forms))))
        procs))

(defn- clutch-name
  "The name of the clutch this process acts for; \"legacy\" for the legacy home."
  []
  (let [[tag v] (clutch/current)] (if (= :clutch tag) (:name v) "legacy")))

(defn- census-of
  "What runs around the gate, given the starts that hold now (`records`), this container's
   processes `procs`, the nido verbs that are not light (`verbs`) and the Job Enclosures that run
   (`jobs`): `{:jobs-slice [...] :started-by-services [...]}` — every running Job container no
   admitted start names as its container or awaits, nor any start, admitted or waiting, is taken in by
   a process of (a preview's wrapper), `{:enclosure id}`; and every process one of
   nido's long-running services in this container started, directly or not, that is of a named
   kind (`named-kind`) and that no admitted start's allocation holds, `{:pid :started :command
   :service :kind}`. A service's own processes, its tool calls, the light verbs it runs and a
   start still waiting at the gate in this container (`local?`) are none of these; a container's reservation is no allocation, and
   holds nothing of the script that made it [pool-holds-whole-requests, bypass-is-closed-unadmitted-reading]."
  [records procs verbs jobs cgroup-of]
  (let [admitted (filter #(and (= :admitted (:state %)) (nil? (:pool %))) records)
        ;; a waiter's pid is its own container's: another's names some other process here, or none
        waiting  (set (keep #(when (and (= :waiting (:state %)) (nil? (:pool %)) (local? %)) (:holder %)) records))
        held     (-> #{}
                     (into (keep #(some-> (or (:container %) (:awaits %)) :enclosure str)) admitted)
                     (into (comp (remove :pool) (keep #(get-in % [:container :tag]))) records))
        parent   (into {} (map (juxt :pid :ppid)) procs)
        tag-of   (into {} (map (juxt :pid :tag)) procs)
        chain    (fn [pid] (loop [p pid acc [] seen #{}]
                             (if (or (nil? p) (zero? p) (seen p)) acc
                                 (recur (parent p) (conj acc p) (conj seen p)))))
        service  (services-in procs)
        row      (fn [{:keys [pid started command]}]
                   (cond-> {:pid pid :command (subs command 0 (min 300 (count command)))}
                     started (assoc :started started)))]
    {:jobs-slice (vec (for [id (sort jobs) :when (not (held id))] {:enclosure id}))
     :started-by-services
     (vec (for [{:keys [pid command lease] :as p} procs
                :when (not (or (service pid) (waiting pid)))
                :let [by-svc (some service (rest (chain pid)))
                      kind   (when by-svc (named-kind verbs command))
                      ;; a process whose environment ps does not show carries its nearest
                      ;; ancestor's Enclosure tag, as it inherited it
                      tag    (some tag-of (chain pid))]
                :when (and kind (not (some #(containment % (cgroup-of pid) (chain pid) tag lease) admitted)))]
            (assoc (row p) :service by-svc :kind kind)))}))

(defn- ^:dynamic *census-root*
  "Where the census lines live: beside the admission log, under the machine directory."
  []
  (file (clutch/machine-dir) "admission" "census"))

(defn ^{:malli/schema [:=> [:cat :int] [:maybe :map]]}
  census!
  "Count, at `now`, what runs around the gate as this process sees it (`census-of`), and append it
   as one line to the census beside the admission log; answers the line, or nil — nothing appended —
   where the processes could not be read. A line taken in a container names what it looked at: its
   `:clutch`, its `:host` and the `:services` whose processes run there; one taken on a host all of
   nido's processes share names none of the three, and looked at every service of every clutch.
   Where the running Jobs could not be listed it holds no `:jobs-slice`. Admits, orders and ends
   nothing [throughput-is-a-separate-reading]."
  [now]
  (when-let [procs (*read-census-processes*)]
    (let [jobs (*read-live-jobs*)
          c    (census-of (read-records) procs (or (heavy-verbs) #{}) (or jobs #{}) *cgroup-of*)
          host (*own-host*)
          line (cond-> (assoc c :at now)
                 (nil? jobs) (dissoc :jobs-slice)
                 host        (assoc :host host
                                    :clutch (clutch-name)
                                    :services (vec (sort (set (vals (services-in procs)))))))
          dir  (*census-root*)
          f    (file dir (str (* log-day-ms (quot now log-day-ms)) ".edn"))]
      (.mkdirs (io/file (str dir)))
      (Files/write (.toPath f) (.getBytes (str (pr-str line) "\n") "UTF-8")
                   ^"[Ljava.nio.file.OpenOption;" (into-array OpenOption [StandardOpenOption/CREATE
                                                                          StandardOpenOption/APPEND]))
      line)))

(def census-every-ms
  "How often a census is taken."
  60000)

(defn ^{:malli/schema [:=> [:cat] :any]}
  watch-census!
  "Take a census (`census!`) every minute from now on, on a daemon thread, where this process runs
   in a container of nido's runtime: a service's processes are seen in its own container alone, so
   each service takes its own. Outside one it does nothing — the intake host's census sees every
   process there. A census that throws costs only itself."
  []
  (when (*own-host*)
    (doto (Thread. ^Runnable
                   (fn []
                     (try (census! (System/currentTimeMillis))
                          (catch Exception e
                            (binding [*out* *err*] (println "nido admission: census failed —" (ex-message e)))))
                     (when (try (Thread/sleep (long census-every-ms)) true
                                (catch InterruptedException _ false))
                       (recur)))
                   "nido-census")
      (.setDaemon true)
      (.start))))

(defn ^{:malli/schema [:=> [:cat :int :int] [:vector :map]]}
  censuses
  "Every census line whose :at is in [from, to), oldest first: {:at :jobs-slice
   :started-by-services :clutch :host :services}, as `census!` wrote them. A line that does not parse is left out."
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
