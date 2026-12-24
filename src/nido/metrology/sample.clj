(ns nido.metrology.sample
  "Read the host, nido's units, their JVMs, Postgres clusters, named directories and the agent
   conversations on the machine as Points.

   A Point is one measured value of a unit: {:unit :metric :t :v}, with :partial true where its
   source misses part of what it counts, and a :label where the unit holds several of what the
   metric measures — a JVM's pid, a database's name, a model — so each is a series of its own. Its unit is a unit name (a scope or service unit),
   \"host\", a block device, a named directory or an agent conversation — never a session, run or
   workstream: owners are decoded only through `nido.platform.process/scope-owner`, and an agent
   conversation's unit name through `agent-unit`, by whoever reads the series. A counter
   is stored as the cumulative value read; which a metric is lives in `metric-catalog`.

   HIDES where each figure comes from and how its text is parsed: the providers' conversation logs
   — Claude Code's transcripts and its subagents', Codex's rollouts — how a message's usage is told
   apart from a repeat of it, and how long a gap between messages still counts as busy; /proc's stat, loadavg, meminfo,
   vmstat, diskstats, pressure, file-nr and per-pid io, comm and cmdline; cgroup v2's memory, cpu, pids, io,
   pressure, memory.events and cgroup.controllers files; df's, jstat's, psql's and du's output — and which units
   exist, discovered from the cgroup tree at each pass. Every reader is a pure function of the
   roots and captured outputs it is handed, so a fixture tests it; `sample!` alone reads the live
   host and runs the tools, each call under a time limit. A figure with no source — a tool call
   killed at its limit among them — yields no point, never a zero."
  (:require
   [babashka.fs :as fs]
   [cheshire.core :as json]
   [clojure.edn :as edn]
   [clojure.string :as str]
   [nido.platform.admission :as admission]
   [nido.platform.clutch :as clutch]
   [nido.platform.core :as core]
   [nido.platform.enclosure :as enclosure]
   [nido.platform.launch :as launch]
   [nido.platform.presence :as presence]))

;; ── the catalog ──────────────────────────────────────────────────────────────

(def ^:private catalog
  {:host/cpu-user-seconds      {:layer :host :kind :counter :uom "s" :source "/proc/stat `cpu` line: user + nice, in USER_HZ (1/100 s)"}
   :host/cpu-system-seconds    {:layer :host :kind :counter :uom "s" :source "/proc/stat `cpu` line: system + irq + softirq, in USER_HZ"}
   :host/cpu-iowait-seconds    {:layer :host :kind :counter :uom "s" :source "/proc/stat `cpu` line: iowait, in USER_HZ"}
   :host/cpu-idle-seconds      {:layer :host :kind :counter :uom "s" :source "/proc/stat `cpu` line: idle, in USER_HZ"}
   :host/load1                 {:layer :host :kind :gauge :uom "runnable tasks" :source "/proc/loadavg field 1"}
   :host/load5                 {:layer :host :kind :gauge :uom "runnable tasks" :source "/proc/loadavg field 2"}
   :host/load15                {:layer :host :kind :gauge :uom "runnable tasks" :source "/proc/loadavg field 3"}
   :host/cpu-busy              {:layer :host :kind :gauge :uom "cores" :source "macOS: `iostat -c 2 -w 1` busy share × cores, its 1-minute decaying average — the reading the admission gate admits on (nido.platform.admission/measured-cpu-busy)"}
   :host/psi-cpu-some-us       {:layer :host :kind :counter :uom "µs" :source "/proc/pressure/cpu `some` total="}
   :host/psi-memory-some-us    {:layer :host :kind :counter :uom "µs" :source "/proc/pressure/memory `some` total="}
   :host/psi-memory-full-us    {:layer :host :kind :counter :uom "µs" :source "/proc/pressure/memory `full` total="}
   :host/psi-io-some-us        {:layer :host :kind :counter :uom "µs" :source "/proc/pressure/io `some` total="}
   :host/psi-io-full-us        {:layer :host :kind :counter :uom "µs" :source "/proc/pressure/io `full` total="}
   :host/mem-total-bytes       {:layer :host :kind :gauge :uom "bytes" :source "/proc/meminfo MemTotal"}
   :host/mem-available-bytes   {:layer :host :kind :gauge :uom "bytes" :source "/proc/meminfo MemAvailable"}
   :host/swap-used-bytes       {:layer :host :kind :gauge :uom "bytes" :source "/proc/meminfo SwapTotal − SwapFree"}
   :host/swap-in-pages         {:layer :host :kind :counter :uom "pages" :source "/proc/vmstat pswpin"}
   :host/swap-out-pages        {:layer :host :kind :counter :uom "pages" :source "/proc/vmstat pswpout"}
   :host/open-fds              {:layer :host :kind :gauge :uom "file handles" :source "/proc/sys/fs/file-nr field 1"}
   :host/io-controller         {:layer :host :kind :gauge :uom "1 present / 0 absent" :source "cgroup.controllers of nido.slice: whether it lists io"}
   :disk/read-bytes            {:layer :host :kind :counter :uom "bytes" :source "/proc/diskstats sectors read (field 6) × 512, per whole block device"}
   :disk/write-bytes           {:layer :host :kind :counter :uom "bytes" :source "/proc/diskstats sectors written (field 10) × 512, per whole block device"}
   :disk/io-ms                 {:layer :host :kind :counter :uom "ms" :source "/proc/diskstats time doing I/O (field 13), per whole block device"}
   :disk/free-bytes            {:layer :host :kind :gauge :uom "bytes" :source "df -Pk line of the filesystem: Available column × 1024"}
   :disk/size-bytes            {:layer :host :kind :gauge :uom "bytes" :source "df -Pk line of the filesystem: 1024-blocks column × 1024"}
   :unit/mem-bytes             {:layer :unit :kind :gauge :uom "bytes" :source "the unit's memory.current"}
   :unit/mem-peak-bytes        {:layer :unit :kind :gauge :uom "bytes" :source "the unit's memory.peak"}
   :unit/cpu-usec              {:layer :unit :kind :counter :uom "µs" :source "the unit's cpu.stat usage_usec"}
   :unit/cpu-pct               {:layer :unit :kind :gauge :uom "%" :source "macOS: ps %cpu summed over an Enclosure's members, reconstructed from the tag their environment carries (:partial)"}
   :unit/pids                  {:layer :unit :kind :gauge :uom "tasks" :source "the unit's pids.current"}
   :unit/oom-events            {:layer :unit :kind :counter :uom "events" :source "the unit's memory.events `oom`: times its memory reached a limit and an allocation was about to fail, its own limit or, for a slice, any below it"}
   :unit/oom-kills             {:layer :unit :kind :counter :uom "processes" :source "the unit's memory.events `oom_kill`: its processes killed by any OOM killer, at its own limit or outside it"}
   :unit/psi-cpu-some-us       {:layer :unit :kind :counter :uom "µs" :source "the unit's cpu.pressure `some` total="}
   :unit/psi-memory-some-us    {:layer :unit :kind :counter :uom "µs" :source "the unit's memory.pressure `some` total="}
   :unit/psi-memory-full-us    {:layer :unit :kind :counter :uom "µs" :source "the unit's memory.pressure `full` total="}
   :unit/psi-io-some-us        {:layer :unit :kind :counter :uom "µs" :source "the unit's io.pressure `some` total="}
   :unit/psi-io-full-us        {:layer :unit :kind :counter :uom "µs" :source "the unit's io.pressure `full` total="}
   :unit/io-read-bytes         {:layer :unit :kind :counter :uom "bytes" :source "the unit's io.stat rbytes= summed over devices; without io.stat, /proc/<pid>/io read_bytes summed over its live members (:partial)"}
   :unit/io-write-bytes        {:layer :unit :kind :counter :uom "bytes" :source "the unit's io.stat wbytes= summed over devices; without io.stat, /proc/<pid>/io write_bytes summed over its live members (:partial)"}
   :readings/lag               {:layer :unit :kind :gauge :uom "log positions" :source "core/derivation.edn :lag, under the core's service: how far its readings' engine is behind the log's end"}
   :readings/step-p99-ms       {:layer :unit :kind :gauge :uom "ms" :source "core/derivation.edn :step-ms :p99-ms, of the last 10 to 20 minutes"}
   :readings/commit-p50-ms     {:layer :unit :kind :gauge :uom "ms" :source "core/derivation.edn :commit-ms :p50-ms, of the last 10 to 20 minutes"}
   :readings/commit-p99-ms     {:layer :unit :kind :gauge :uom "ms" :source "core/derivation.edn :commit-ms :p99-ms, of the last 10 to 20 minutes"}
   :readings/heap-after-collection-bytes {:layer :unit :kind :gauge :uom "bytes" :source "core/derivation.edn :heap-after-collection-mb × 1048576: the core's old generation after its last collection"}
   :readings/resident-streams  {:layer :unit :kind :gauge :uom "streams" :source "core/derivation.edn :resident"}
   :readings/store-bytes       {:layer :unit :kind :gauge :uom "bytes" :source "core/derivation.edn :store-bytes"}
   :readings/halts             {:layer :unit :kind :counter :uom "halts" :source "core/derivation.edn :halts: times memory over its hard budget stopped the engine since the core started"}
   :readings/cpu-ms            {:layer :unit :kind :counter :uom "ms" :source "core/derivation.edn :cpu-ms: the engine's thread"}
   :readings/allocated-bytes   {:layer :unit :kind :counter :uom "bytes" :source "core/derivation.edn :allocated-bytes: the engine's thread"}
   :jvm/heap-used-bytes        {:layer :jvm :kind :gauge :uom "bytes" :label "the JVM's pid" :source "jstat -gc columns S0U + S1U + EU + OU (KiB) × 1024, of one JVM"}
   :jvm/heap-capacity-bytes    {:layer :jvm :kind :gauge :uom "bytes" :label "the JVM's pid" :source "jstat -gc columns S0C + S1C + EC + OC (KiB) × 1024, of one JVM"}
   :jvm/metaspace-used-bytes   {:layer :jvm :kind :gauge :uom "bytes" :label "the JVM's pid" :source "jstat -gc column MU (KiB) × 1024, of one JVM"}
   :jvm/gc-seconds             {:layer :jvm :kind :counter :uom "s" :label "the JVM's pid" :source "jstat -gc column GCT, of one JVM"}
   :jvm/threads                {:layer :jvm :kind :gauge :uom "threads" :label "the JVM's pid" :source "jstat -snap java.threads.live, of one JVM"}
   :jvm/live-count             {:layer :jvm :kind :gauge :uom "processes" :source "processes under /proc whose comm is java (unit \"host\")"}
   :pg/db-size-bytes           {:layer :pg :kind :gauge :uom "bytes" :label "the database's name" :source "psql catalog query: pg_database_size of each connectable database, its name hex-encoded"}
   :pg/connections             {:layer :pg :kind :gauge :uom "backends" :source "psql catalog query: count(*) from pg_stat_activity"}
   :pg/max-connections         {:layer :pg :kind :gauge :uom "backends" :source "psql catalog query: current_setting('max_connections')"}
   :dir/size-bytes             {:layer :dir :kind :gauge :uom "bytes" :source "du -sk of the directory, one call each: the KiB it opens with × 1024"}
   :agent/input-tokens         {:layer :agent :kind :counter :uom "tokens" :label "the model that spent them" :source "Claude transcripts: message.usage input_tokens, once per message id; Codex rollouts: input_tokens − cached_input_tokens − cache_write_input_tokens"}
   :agent/output-tokens        {:layer :agent :kind :counter :uom "tokens" :label "the model that spent them" :source "Claude transcripts: message.usage output_tokens, once per message id; Codex rollouts: output_tokens (reasoning included)"}
   :agent/cache-read-tokens    {:layer :agent :kind :counter :uom "tokens" :label "the model that spent them" :source "Claude transcripts: message.usage cache_read_input_tokens; Codex rollouts: cached_input_tokens"}
   :agent/cache-write-tokens   {:layer :agent :kind :counter :uom "tokens" :label "the model that spent them" :source "Claude transcripts: message.usage cache_creation_input_tokens; Codex rollouts: cache_write_input_tokens, where the rollout carries it"}
   :agent/busy-ms              {:layer :agent :kind :counter :uom "ms" :source "the conversation's message timestamps, one per message id, in time order: the sum of every gap between consecutive ones shorter than 5 minutes"}
   :agent/conversation-input-tokens       {:layer :agent :kind :counter :uom "tokens" :source "under the conversation's unit: the input tokens of every unit of the conversation, its subagents' included, every model summed — each message once, by its id, across all of its files"}
   :agent/conversation-output-tokens      {:layer :agent :kind :counter :uom "tokens" :source "as :agent/conversation-input-tokens, of output tokens"}
   :agent/conversation-cache-read-tokens  {:layer :agent :kind :counter :uom "tokens" :source "as :agent/conversation-input-tokens, of cache-read tokens"}
   :agent/conversation-cache-write-tokens {:layer :agent :kind :counter :uom "tokens" :source "as :agent/conversation-input-tokens, of cache-write tokens"}
   :agent/conversation-busy-ms {:layer :agent :kind :counter :uom "ms" :source "under the conversation's unit: the busy ms of every unit of the conversation, its subagents' included, summed"}
   :agent/first-message-ms     {:layer :agent :kind :gauge :uom "epoch ms" :label "the directory the conversation's log records it ran in, where it records one" :source "the conversation's earliest message timestamp; Claude transcripts' first cwd, Codex rollouts' session_meta cwd"}
   :agent/pass                 {:layer :agent :kind :gauge :uom "epoch ms" :source "one point per :agents pass, under unit agent-pass, whose value is the pass's own time"}})

(defn ^{:malli/schema [:=> [:cat] :map]}
  metric-catalog
  "Every metric: its layer (:host, :unit, :jvm, :pg, :dir or :agent), whether it is a :counter or a
   :gauge, its unit of measure and the source it is read from — and, for a metric whose points
   carry a :label, what the label names."
  []
  catalog)

;; ── parsing helpers ──────────────────────────────────────────────────────────

(defn- read-text
  "A file's contents, or nil where it is absent or unreadable. As bytes: a /proc or cgroup file
   reports size 0."
  [path]
  (try (when (fs/regular-file? path) (String. (fs/read-all-bytes path) "UTF-8")) (catch Exception _ nil)))

(defn- ->num [s] (when s (or (parse-long s) (parse-double s))))

(defn- point [unit metric t v] {:unit unit :metric metric :t t :v v})

(defn- pressure-totals
  "{:some <µs> :full <µs>} from a PSI file's text."
  [text]
  (into {} (for [[_ k n] (re-seq #"(?m)^(some|full) .*total=(\d+)" (str text))] [(keyword k) (parse-long n)])))

;; ── host ─────────────────────────────────────────────────────────────────────

(def ^:private user-hz 100)

(defn- cpu-points [proc-root t]
  (when-let [line (some->> (read-text (str proc-root "/stat")) (re-find #"(?m)^cpu .*$"))]
    (let [[user nice system idle iowait irq softirq] (map parse-long (rest (str/split (str/trim line) #"\s+")))
          s #(/ (double %) user-hz)]
      (when (and user nice system idle)
        (cond-> [(point "host" :host/cpu-user-seconds t (s (+ user nice)))
                 (point "host" :host/cpu-system-seconds t (s (+ system (or irq 0) (or softirq 0))))
                 (point "host" :host/cpu-idle-seconds t (s idle))]
          iowait (conj (point "host" :host/cpu-iowait-seconds t (s iowait))))))))

(defn- load-points [proc-root t]
  (when-let [[a b c] (some-> (read-text (str proc-root "/loadavg")) str/trim (str/split #"\s+"))]
    (keep (fn [[m s]] (some->> (->num s) (point "host" m t)))
          [[:host/load1 a] [:host/load5 b] [:host/load15 c]])))

(defn- psi-points [root unit prefix t]
  (for [[res k] [["cpu" :some] ["memory" :some] ["memory" :full] ["io" :some] ["io" :full]]
        :let [file (str root "/" (if (= "unit" prefix) (str res ".pressure") (str "pressure/" res)))
              v (get (pressure-totals (read-text file)) k)]
        :when v]
    (point unit (keyword prefix (str "psi-" res "-" (name k) "-us")) t v)))

(defn- meminfo [proc-root]
  (into {} (for [[_ k n] (re-seq #"(?m)^(\w+):\s+(\d+)\s*kB" (str (read-text (str proc-root "/meminfo"))))]
             [k (* 1024 (parse-long n))])))

(defn- memory-points [proc-root t]
  (let [mi (meminfo proc-root)
        vm (into {} (for [[_ k n] (re-seq #"(?m)^(\w+) (\d+)$" (str (read-text (str proc-root "/vmstat"))))]
                      [k (parse-long n)]))]
    (cond-> []
      (mi "MemTotal") (conj (point "host" :host/mem-total-bytes t (mi "MemTotal")))
      (mi "MemAvailable") (conj (point "host" :host/mem-available-bytes t (mi "MemAvailable")))
      (and (mi "SwapTotal") (mi "SwapFree")) (conj (point "host" :host/swap-used-bytes t (- (mi "SwapTotal") (mi "SwapFree"))))
      (vm "pswpin") (conj (point "host" :host/swap-in-pages t (vm "pswpin")))
      (vm "pswpout") (conj (point "host" :host/swap-out-pages t (vm "pswpout"))))))

(defn- whole-disk?
  "Whether a /proc/diskstats device name is a whole block device: not a loop or ram device, and
   not a partition (sda1, nvme0n1p2, mmcblk0p1, vda3)."
  [dev]
  (not (or (re-matches #"(loop|ram|zram)\d+" dev)
           (re-matches #"(sd|vd|xvd|hd)[a-z]+\d+" dev)
           (re-matches #"(nvme\d+n\d+|mmcblk\d+)p\d+" dev))))

(defn- diskstat-points [proc-root t]
  (for [line (some-> (read-text (str proc-root "/diskstats")) str/split-lines)
        :let [f (str/split (str/trim line) #"\s+")]
        :when (>= (count f) 13)
        :let [dev (nth f 2)]
        :when (whole-disk? dev)
        [m v] [[:disk/read-bytes (* 512 (parse-long (nth f 5)))]
               [:disk/write-bytes (* 512 (parse-long (nth f 9)))]
               [:disk/io-ms (parse-long (nth f 12))]]]
    (point dev m t v)))

(defn- df-points
  "Free space and size of the one filesystem `df-out` — `df -Pk` of one path — answers for, under
   its device (the Filesystem column, less a leading /dev/). Output that is not exactly a header
   and one whole line — a newline in a name splits it — yields no point, never another device's."
  [df-out t]
  (let [[header line & more] (str/split-lines (str df-out))
        [_ fsys blocks avail] (when (and header line (empty? more))
                                (re-matches #"(\S+)\s+(\d+)\s+\d+\s+(\d+)\s+\d+%\s+/.*" line))]
    (when fsys
      (let [dev (str/replace fsys #"^/dev/" "")]
        [(point dev :disk/size-bytes t (* 1024 (parse-long blocks)))
         (point dev :disk/free-bytes t (* 1024 (parse-long avail)))]))))

(defn- fd-points [proc-root t]
  (some->> (read-text (str proc-root "/sys/fs/file-nr")) str/trim (re-find #"^\d+") parse-long
           (point "host" :host/open-fds t) vector))

(defn- manager-dirs
  "The user managers' cgroups under `cgroup-root` (user.slice/user-*.slice/user@*.service)."
  [cgroup-root]
  (sort (map str (fs/glob cgroup-root "user.slice/user-*.slice/user@*.service"))))

(defn- nido-slice [cgroup-root]
  (some #(let [d (str % "/nido.slice")] (when (fs/directory? d) d)) (manager-dirs cgroup-root)))

(defn- io-controller-points [cgroup-root t]
  (when-let [controllers (some-> (nido-slice cgroup-root) (str "/cgroup.controllers") read-text)]
    [(point "host" :host/io-controller t (if (some #{"io"} (str/split (str/trim controllers) #"\s+")) 1 0))]))

(defn ^{:malli/schema [:=> [:cat :string :string :string :int] [:vector :Point]]}
  host-points
  "The host's points at `t`, read under a /proc root and a cgroup root, with free space from
   `df-out`, captured `df -Pk` output: CPU time, load, PSI, memory and swap, each whole disk's
   I/O, free space per filesystem, open fds, and whether nido.slice has the io controller."
  [proc-root cgroup-root df-out t]
  (vec (concat (cpu-points proc-root t) (load-points proc-root t) (psi-points proc-root "host" "host" t)
               (memory-points proc-root t) (diskstat-points proc-root t) (df-points df-out t)
               (fd-points proc-root t) (io-controller-points cgroup-root t))))

;; ── units ────────────────────────────────────────────────────────────────────

(def ^:private class-slices
  "nido.slice's slices whose cgroups hold every unit under them: every slice an Enclosure driver
   places Enclosures under, so none of its classes goes unmeasured."
  enclosure/aggregate-slices)

(defn ^{:malli/schema [:=> [:cat :string] [:map-of :string :string]]}
  unit-census
  "Every nido unit's cgroup under `cgroup-root`, as {unit-name dir}: nido.slice's class slices
   (`class-slices` — nido-jobs.slice, nido-sessions.slice and nido-operator.slice) themselves and
   each cgroup directly under them, and each nido-*.service
   a user manager runs. A slice is a unit of its own because what it counts outlives the scopes
   under it: a scope the kernel killed whole is gone before a pass can read it, and its kill is
   then in its slice's memory.events alone. Throws where a directory cannot be listed, so a walk
   that does not complete is a failure, never an empty set."
  [cgroup-root]
  (into (sorted-map)
        (concat
         (when-let [ns (nido-slice cgroup-root)]
           (for [slice (sort class-slices)
                 :let [d (str ns "/" slice)]
                 :when (fs/directory? d)
                 u (cons d (filter fs/directory? (fs/list-dir d)))]
             [(str (fs/file-name u)) (str u)]))
         (for [m (manager-dirs cgroup-root)
               u (fs/glob m "*/nido-*.service")
               :when (fs/directory? u)]
           [(str (fs/file-name u)) (str u)]))))

(defn- member-pids
  "Every pid in cgroup `dir` and the cgroups below it."
  [dir]
  (into (vec (keep parse-long (some-> (read-text (str dir "/cgroup.procs")) str/split-lines)))
        (mapcat member-pids)
        (filter fs/directory? (try (fs/list-dir dir) (catch Exception _ [])))))

(defn- unit-io-points
  "A unit's I/O bytes: from its io.stat where it has one; else the sum of /proc/<pid>/io over its
   live members, every point :partial true — what members that already exited did is not in it.
   One source per unit, never both."
  [unit dir proc-root t]
  (if-let [io (read-text (str dir "/io.stat"))]
    (let [sum (fn [k] (reduce + 0 (map (comp parse-long second) (re-seq (re-pattern (str "\\b" k "=(\\d+)")) io))))]
      [(point unit :unit/io-read-bytes t (sum "rbytes"))
       (point unit :unit/io-write-bytes t (sum "wbytes"))])
    (let [ios (keep #(read-text (str proc-root "/" % "/io")) (member-pids dir))
          sum (fn [k] (reduce + 0 (keep #(some->> % (re-find (re-pattern (str "(?m)^" k ": (\\d+)"))) second parse-long) ios)))]
      (when (seq ios)
        [(assoc (point unit :unit/io-read-bytes t (sum "read_bytes")) :partial true)
         (assoc (point unit :unit/io-write-bytes t (sum "write_bytes")) :partial true)]))))

(defn- one-unit-points [unit dir proc-root t]
  (let [n (fn [file] (some-> (read-text (str dir "/" file)) str/trim ->num))]
    (concat
     (keep (fn [[m file]] (some->> (n file) (point unit m t)))
           [[:unit/mem-bytes "memory.current"] [:unit/mem-peak-bytes "memory.peak"] [:unit/pids "pids.current"]])
     (some->> (read-text (str dir "/cpu.stat")) (re-find #"(?m)^usage_usec (\d+)") second parse-long
              (point unit :unit/cpu-usec t) vector)
     (when-let [events (read-text (str dir "/memory.events"))]
       (keep (fn [[m k]] (some->> (re-find (re-pattern (str "(?m)^" k " (\\d+)$")) events) second parse-long
                                  (point unit m t)))
             [[:unit/oom-events "oom"] [:unit/oom-kills "oom_kill"]]))
     (psi-points dir unit "unit" t)
     (unit-io-points unit dir proc-root t))))

(defn ^{:malli/schema [:=> [:cat [:map-of :string :string] :string :int] [:vector :Point]]}
  unit-points
  "The points at `t` of every unit in `units` — a census `unit-census` took, {unit-name dir} — read
   from each unit's cgroup directory, and a /proc root for the members' /proc/<pid>/io, each named
   by its unit name. It walks no tree itself, so a pass's points are of the units its census, and
   so its coverage, names."
  [units proc-root t]
  (vec (mapcat (fn [[unit dir]] (one-unit-points unit dir proc-root t)) units)))

(def ^:private usage-metric
  {:mem-bytes :unit/mem-bytes :mem-peak :unit/mem-peak-bytes :cpu-usec :unit/cpu-usec
   :cpu-pct :unit/cpu-pct :io-rbytes :unit/io-read-bytes :io-wbytes :unit/io-write-bytes})

(defn ^{:malli/schema [:=> [:cat [:map-of :string :map] :int] [:vector :Point]]}
  enclosure-points
  "The points at `t` of every Enclosure in `samples` — {enclosure-id usage}, each usage as the
   Enclosure port's `sample` answers it — each under the Enclosure's id as its unit name, and
   :partial wherever its driver could not see the figure whole. Where the cgroup tree is not there
   to walk (macOS), this is how a :fast pass measures the units nido placed; it knows ids, never
   the work they are for."
  [samples t]
  (vec (for [[id usage] (sort-by key samples)
             [k {:keys [value partial]}] (sort-by key usage)
             :let [m (usage-metric k)]
             :when (and m (number? value))]
         (cond-> (point id m t value) partial (assoc :partial true)))))

;; ── macOS: host and launchd services ─────────────────────────────────────────

(defn ^{:malli/schema [:=> [:cat :string :string :string :string :int [:? [:maybe :double]]] [:vector :Point]]}
  darwin-host-points
  "The host's points at `t` on macOS, where there is no /proc: load from `sysctl -n vm.loadavg`
   (`{ 1.0 2.0 3.0 }`), swap used from `sysctl -n vm.swapusage`, total memory from
   `sysctl -n hw.memsize`, and available memory from `vm_stat` — free, inactive and speculative
   pages times its page size, the pages the kernel hands out without paging anything out; and
   `cpu-busy`, the cores busy as the admission gate measured them, when given. A figure its output
   does not hold yields no point."
  ([loadavg-out swap-out memsize-out vmstat-out t]
   (darwin-host-points loadavg-out swap-out memsize-out vmstat-out t nil))
  ([loadavg-out swap-out memsize-out vmstat-out t cpu-busy]
  (let [[l1 l5 l15] (map ->num (re-seq #"\d+(?:\.\d+)?" (str loadavg-out)))
        swap (some->> (re-find #"used = ([\d.]+)M" (str swap-out)) second parse-double)
        total (some-> (str/trim (str memsize-out)) parse-long)
        page (some->> (re-find #"page size of (\d+) bytes" (str vmstat-out)) second parse-long)
        pages (fn [k] (some->> (re-find (re-pattern (str "(?m)^Pages " k ":\\s+(\\d+)")) (str vmstat-out))
                               second parse-long))
        avail (when (and page (pages "free") (pages "inactive"))
                (* page (+ (pages "free") (pages "inactive") (or (pages "speculative") 0))))]
    (vec (keep (fn [[m v]] (when v (point "host" m t v)))
               [[:host/load1 l1] [:host/load5 l5] [:host/load15 l15]
                [:host/swap-used-bytes (some-> swap (* 1024 1024) long)]
                [:host/mem-total-bytes total] [:host/mem-available-bytes avail]
                [:host/cpu-busy cpu-busy]])))))

(defn ^{:malli/schema [:=> [:cat :string] [:map-of :string :int]]}
  launchd-services
  "nido's running launchd services from `launchctl list` output, as {label pid}: every label under
   `dev.nido.` with a pid. A service launchd holds but is not running (pid `-`) is not in it."
  [launchctl-out]
  (into (sorted-map)
        (for [[_ pid label] (re-seq #"(?m)^(\d+)\s+\S+\s+(dev\.nido\.\S+)$" (str launchctl-out))]
          [label (parse-long pid)])))

(defn ^{:malli/schema [:=> [:cat [:map-of :string :int] :string :int] [:vector :Point]]}
  service-points
  "Each launchd service's points at `t`, under its label, from `ps -o pid=,rss=,%cpu= -p …` output:
   resident memory and CPU percent of the service's own process. Every point is :partial: a
   service's children are not summed — the Jobs it launches are Enclosures of their own, measured
   under their ids — and RSS is not a cgroup's memory.current."
  [services ps-out t]
  (let [label-of (into {} (map (fn [[l p]] [p l])) services)]
    (vec (for [[_ pid rss cpu] (re-seq #"(?m)^\s*(\d+)\s+(\d+)\s+([\d.]+)\s*$" (str ps-out))
               :let [label (label-of (parse-long pid))]
               :when label
               p [(point label :unit/mem-bytes t (* 1024 (parse-long rss)))
                  (point label :unit/cpu-pct t (parse-double cpu))]]
           (assoc p :partial true)))))

;; ── the core's readings ──────────────────────────────────────────────────────

(def ^:private readings-fresh-ms
  "What the core last said of its readings is a sample of now for this long; an idle core says
   nothing further, and yields no point."
  60000)

(defn ^{:malli/schema [:=> [:cat :string [:maybe :string] :int] [:vector :Point]]}
  readings-points
  "The points of the readings' engine inside the core at `t`, under the core's service `unit`, from
   the text of the file it says what it is doing in (core/derivation.edn): none where there is no
   file, it does not read, or it was written more than a minute before."
  [unit text t]
  (let [s (try (edn/read-string (str text)) (catch Exception _ nil))
        at (when (map? s) (:at s))]
    (if-not (and (int? at) (<= (- t at) readings-fresh-ms))
      []
      (vec (for [[m v] [[:readings/lag (:lag s)]
                        [:readings/step-p99-ms (get-in s [:step-ms :p99-ms])]
                        [:readings/commit-p50-ms (get-in s [:commit-ms :p50-ms])]
                        [:readings/commit-p99-ms (get-in s [:commit-ms :p99-ms])]
                        [:readings/heap-after-collection-bytes (some-> (:heap-after-collection-mb s) (* 1048576))]
                        [:readings/resident-streams (:resident s)]
                        [:readings/store-bytes (:store-bytes s)]
                        [:readings/halts (:halts s)]
                        [:readings/cpu-ms (:cpu-ms s)]
                        [:readings/allocated-bytes (:allocated-bytes s)]]
                 :when (number? v)]
             (point unit m t v))))))

(defn- core-readings
  "The readings' points of the core under nido home `home`, where the pass covers its service."
  [home covered t]
  (when-let [text (read-text (str home "/core/derivation.edn"))]
    (let [{:keys [unit label]} (clutch/service-name :core)]
      (when-let [u (some covered [(str unit ".service") label])] (readings-points u text t)))))

;; ── JVMs ─────────────────────────────────────────────────────────────────────

(defn- jstat-gc
  "The figures of `jstat -gc` output: its header line and the value line under it, as {column n}."
  [out]
  (let [lines (vec (str/split-lines (str out)))]
    (some (fn [i]
            (let [h (str/split (str/trim (nth lines i)) #"\s+")]
              (when (and (some #{"GCT"} h) (< (inc i) (count lines)))
                (let [vs (str/split (str/trim (nth lines (inc i))) #"\s+")]
                  (when (= (count h) (count vs))
                    (into {} (map (fn [k v] [k (->num v)]) h vs)))))))
          (range (count lines)))))

(defn- jvm-figures [out]
  (let [gc (jstat-gc out)
        kib #(* 1024.0 (reduce + 0 (keep gc %)))
        threads (some->> (re-find #"(?m)^java\.threads\.live=(\d+)" (str out)) second parse-long)]
    (cond-> {}
      gc (assoc :jvm/heap-used-bytes (kib ["S0U" "S1U" "EU" "OU"])
                :jvm/heap-capacity-bytes (kib ["S0C" "S1C" "EC" "OC"]))
      (get gc "MU") (assoc :jvm/metaspace-used-bytes (* 1024.0 (gc "MU")))
      (get gc "GCT") (assoc :jvm/gc-seconds (double (gc "GCT")))
      threads (assoc :jvm/threads threads))))

(defn- java-pids
  "The pids under a /proc root whose comm is java."
  [proc-root]
  (sort (for [d (try (fs/list-dir proc-root) (catch Exception _ []))
              :let [pid (parse-long (str (fs/file-name d)))]
              :when pid
              :when (= "java" (some-> (read-text (str d "/comm")) str/trim))]
          pid)))

(defn ^{:malli/schema [:=> [:cat :string [:vector [:map [:unit :string] [:pid :int] [:jstat-out :string]]] :int] [:vector :Point]]}
  jvm-points
  "Every JVM's points from its captured jstat output — `jstat -gc` with `jstat -snap`'s lines after
   it — under the unit its pid's cgroup names, each labelled with its pid, so two JVMs of one unit
   are two series and one exiting ends its own; and the live-JVM count, the processes under a /proc
   root whose comm is java, under \"host\". A JVM whose output holds no figure (no hsperfdata)
   yields no point."
  [proc-root jvms t]
  (vec (concat
        (for [{:keys [unit pid jstat-out]} jvms
              [m v] (jvm-figures jstat-out)]
          (assoc (point unit m t v) :label (str pid)))
        (when (fs/directory? proc-root)
          [(point "host" :jvm/live-count t (count (java-pids proc-root)))]))))

;; ── Postgres ─────────────────────────────────────────────────────────────────

(defn- unhex
  "The UTF-8 text whose bytes `hex` (an even-length lower-case hex string) spells."
  [hex]
  (String. (byte-array (map #(unchecked-byte (Integer/parseInt (apply str %) 16)) (partition 2 hex)))
           "UTF-8"))

(def ^:private pg-query
  (str "select 'db|' || encode(convert_to(datname::text, 'UTF8'), 'hex') || '|' || pg_database_size(datname)"
       " from pg_database where datallowconn"
       " union all select 'conn|' || count(*) from pg_stat_activity"
       " union all select 'maxconn|' || current_setting('max_connections')"))

(defn ^{:malli/schema [:=> [:cat :string :string :int] [:vector :Point]]}
  pg-points
  "One Postgres cluster's points from its catalog query's output (`psql -At`), under its scope's
   unit: each connectable database's size as :pg/db-size-bytes labelled with the database's name,
   its connections and its connection limit. The query writes each name hex-encoded, so no byte of
   it — a newline, a `|` — can split its line or pass for another database's."
  [unit psql-out t]
  (vec (for [line (str/split-lines (str psql-out))
             :let [[_ hex size] (re-matches #"db\|((?:[0-9a-f]{2})+)\|(\d+)" line)
                   db (some-> hex unhex)
                   [_ conn] (re-matches #"conn\|(\d+)" line)
                   [_ maxc] (re-matches #"maxconn\|(\d+)" line)]
             p (cond size [(assoc (point unit :pg/db-size-bytes t (parse-long size)) :label db)]
                     conn [(point unit :pg/connections t (parse-long conn))]
                     maxc [(point unit :pg/max-connections t (parse-long maxc))])]
         p)))

(defn- postmaster-port
  "The port a cluster's postmaster.pid records (its fourth line), or nil."
  [pg-data]
  (some-> (read-text (str pg-data "/postmaster.pid")) str/split-lines (nth 3 nil) str/trim parse-long))

(defn- cluster-parts
  "[home id] of the Postgres cluster whose postmaster runs in unit cgroup `dir`, read off the
   data directory its postmaster was started with (`-D`, in /proc/<pid>/cmdline under
   `proc-root`), which every cluster nido runs keeps at <nido home>/<home>/<id>/pg-data — home one
   of state (id: the instance), shared, templates or test-pg (id: the project). nil where no member
   of the unit was started on a pg-data directory."
  [dir proc-root]
  (some (fn [pid]
          (let [argv (some-> (read-text (str proc-root "/" pid "/cmdline")) (str/split #"\u0000"))
                d    (second (drop-while #(not= "-D" %) argv))]
            (when (and d (= "pg-data" (str (fs/file-name d))))
              (let [id (fs/parent d)]
                [(str (fs/file-name (fs/parent id))) (str (fs/file-name id))]))))
        (member-pids dir)))

(defn- pg-login
  "How `sample!` reads the cluster `cluster-parts` names — home and id — under nido home
   `home-dir`: one psql over TCP to 127.0.0.1 at the port the cluster's own postmaster.pid records,
   against the maintenance database postgres, as the :db-user `db-user-by-home` hands for the home,
   never with a password. nil where the home has no :db-user or the cluster no port."
  [home-dir [home id] db-user-by-home psql]
  (let [user (get db-user-by-home home)
        port (postmaster-port (str (fs/path home-dir home id "pg-data")))]
    (when (and user port)
      {:argv [psql "-h" "127.0.0.1" "-p" (str port) "-U" user "-d" "postgres"
              "-w" "-At" "-X" "-c" pg-query]
       :env {"PGPASSWORD" nil "PGPASSFILE" "/dev/null"}})))

;; ── directories ──────────────────────────────────────────────────────────────

(defn ^{:malli/schema [:=> [:cat [:sequential [:tuple :string :string]] :int] [:vector :Point]]}
  dir-points
  "Named directories' sizes, each under the path it was asked about, from [path du-out] pairs —
   each the `du -sk` output of the one call for that path. Only the size is read from the output:
   the path du prints is never parsed back, so a path no line can hold (one with a newline) is
   still measured as itself. Output that opens with no size yields no point."
  [answers t]
  (vec (for [[path out] answers
             :let [[_ kib] (re-find #"\A(\d+)\t" (str out))]
             :when kib]
         (point path :dir/size-bytes t (* 1024 (parse-long kib))))))

;; ── agent conversations ──────────────────────────────────────────────────────

(def ^:private busy-gap
  "The longest gap between consecutive messages that still counts as busy, exclusive."
  (* 5 60000))

(def ^:private pass-unit "The unit of the point marking that an :agents pass ran." "agent-pass")

(defn- url-enc [s] (java.net.URLEncoder/encode (str s) "UTF-8"))

(defn- url-dec [s] (java.net.URLDecoder/decode (str s) "UTF-8"))

(defn- conversation-unit [provider id]
  (str "agent/" (name provider) "/" (url-enc id)))

(defn- subagent-unit [provider parent agent-type agent-id]
  (str "agent/" (name provider) "/" (url-enc parent) "/" (url-enc agent-type) "/" (url-enc agent-id)))

(defn ^{:malli/schema [:=> [:cat :string]
                       [:maybe [:or
                                [:map {:closed true} [:provider [:enum :claude :codex]] [:conversation :string]]
                                [:map {:closed true} [:provider [:enum :claude :codex]] [:conversation :string]
                                 [:parent :string] [:agent-type :string] [:agent-id :string]]]]]}
  agent-unit
  "An agent conversation's unit name read back: `agent/<provider>/<conversation>` as {:provider
   :conversation}, `agent/<provider>/<parent>/<agent-type>/<agent-id>` — a subagent — as
   {:provider :conversation :parent :agent-type :agent-id}, its conversation `<parent>/<agent-id>`;
   every part URL-encoded in the name. Nil for every unit that names no conversation: the host, a
   scope, a directory, `agent-pass`."
  [unit]
  (let [parts (str/split (str unit) #"/" -1)
        provider ({"claude" :claude "codex" :codex} (second parts))]
    (when (and (= "agent" (first parts)) provider (not-any? str/blank? (drop 2 parts)))
      (try
        (case (count parts)
          3 {:provider provider :conversation (url-dec (nth parts 2))}
          5 (let [[parent agent-type agent-id] (map url-dec (drop 2 parts))]
              {:provider provider :conversation (str parent "/" agent-id)
               :parent parent :agent-type agent-type :agent-id agent-id})
          nil)
        (catch Exception _ nil)))))

(defn- epoch-ms
  "The epoch ms an ISO-8601 time names, or nil."
  [s]
  (when (string? s)
    (try (.toEpochMilli (java.time.Instant/parse s))
         (catch Exception _
           (try (.toEpochMilli (.toInstant (java.time.OffsetDateTime/parse s))) (catch Exception _ nil))))))

(defn- count-of
  "A token count as a source writes it: a non-negative integer, else nil (unknown)."
  [x]
  (when (and (integer? x) (not (neg? x))) (long x)))

(def ^:private token-kinds [:input :output :cache-read :cache-write])

(defn- bad-line
  "`acc` marking line `ord` as one its file holds and the fold could not read whole: under
   :bad-lines, which `read-logged` keeps the file unread for, so no figure holding it reads as
   complete."
  [acc ord]
  (update acc :bad-lines (fnil conj (sorted-set)) ord))

(defn- unread-counts?
  "Whether usage `u` carries, under any of `ks`, a count that does not read as one (`count-of`)."
  [u ks]
  (some #(let [x (get u %)] (and (some? x) (nil? (count-of x)))) ks))

(defn- merge-usage
  "One message read from two of its copies: the largest count of each kind any copy shows — a
   message written across several lines carries its usage on each, the last the most complete —
   and the first model either names."
  [a b]
  (if (nil? a)
    b
    (reduce (fn [m k]
              (let [x (get a k) y (get b k)]
                (assoc m k (cond (nil? x) y (nil? y) x :else (max x y)))))
            (assoc a :model (or (:model a) (:model b)))
            token-kinds)))

;; Each file is folded line by line into what its conversation's figures are made from. A file is
;; read from where its last read ended while it only grew (`file-data`), so an active
;; conversation costs the pass its new lines alone; a cold process reads every file from its start
;; and folds the same lines to the same values.

(defn- earliest
  "`times` ({message-id epoch-ms}) with message `id` at `ts`, the earlier where it is already held:
   a message written across several lines, or held by several files, has one time."
  [times id ts]
  (update times id #(if % (min % ts) ts)))

(defn- fold-claude
  "A Claude transcript's line folded into {:msgs {message-id usage} :times {message-id epoch-ms}
   :cwd dir}: a user or assistant record's time under its message's id — an assistant record's
   message id, a user record's uuid — so a message repeated across lines has one time; an
   assistant record's usage under its message id — the `<synthetic>` model's never; and the
   first directory a record names it ran in."
  [acc o ord _path]
  (let [ty (get o "type")
        msg (get o "message")
        ts (epoch-ms (get o "timestamp"))
        mid (or (when (map? msg) (let [i (get msg "id")] (when (string? i) i))) (get o "uuid") [ty ts])
        cwd (get o "cwd")
        u (when (and (= "assistant" ty) (map? msg) (not= "<synthetic>" (get msg "model"))) (get msg "usage"))
        acc (cond-> acc
              (and ts (#{"user" "assistant"} ty)) (update :times earliest mid ts)
              (and (nil? (:cwd acc)) (string? cwd) (not (str/blank? cwd))) (assoc :cwd cwd)
              ;; a time, a usage or a count the record carries that does not read leaves its
              ;; message's figures short: the line is marked, not taken as read
              (or (and (nil? ts) (some? (get o "timestamp")) (#{"user" "assistant"} ty))
                  (and (some? u) (not (and (map? u) (string? (get msg "id")))))
                  (and (map? u) (some? (get msg "model")) (not (string? (get msg "model"))))
                  (and (map? u) (unread-counts? u ["input_tokens" "output_tokens" "cache_read_input_tokens"
                                                   "cache_creation_input_tokens"])))
              (bad-line ord))]
    (if (and (map? u) (string? (get msg "id")))
      (update-in acc [:msgs (get msg "id")] merge-usage
                 {:model (get msg "model")
                  :input (count-of (get u "input_tokens"))
                  :output (count-of (get u "output_tokens"))
                  :cache-read (count-of (get u "cache_read_input_tokens"))
                  :cache-write (count-of (get u "cache_creation_input_tokens"))})
      acc)))

(defn- codex-usage
  "A Codex usage object as the four kinds: input_tokens counts the cached and cache-written input
   inside it, so they are taken out of it and counted only as what they are."
  [u model]
  (let [inp (count-of (get u "input_tokens"))
        cr (count-of (get u "cached_input_tokens"))
        cw (count-of (get u "cache_write_input_tokens"))]
    {:model model
     :input (when inp (max 0 (- inp (or cr 0) (or cw 0))))
     :output (count-of (get u "output_tokens"))
     :cache-read cr
     :cache-write cw}))

(defn- record-total
  "What a Codex usage record adds to its conversation's running total: its total_tokens, else its
   input and output — the cached input inside the first, the reasoning inside the second — or nil
   where the one it carries does not read."
  [u]
  (if (some? (get u "total_tokens"))
    (count-of (get u "total_tokens"))
    (let [i (count-of (get u "input_tokens")) o (count-of (get u "output_tokens"))]
      (when (and i o) (+ i o)))))

(defn- fold-codex
  "A Codex rollout's line folded into {:id :cwd :model :first-model :records {response-id usage} :fallback {total
   usage} :last-total :times {message-key epoch-ms}}: each line's time but a usage's under what
   names it — its payload's id, else its type and time — so a line two rollouts both hold has one
   time (a usage's time is its :at, settled with its tokens by `codex-points`); the directory its
   session_meta names; each response's usage record — by its response id, or one with none by its
   place in the running total (by its line where it has none), a line written again right after
   itself being one record, and :unplaced where one precedes every running total its rollout tells — at :pos, where
   the running total stands once its response is spent: the total of the token_count right before
   it when that token_count is its response's (nothing between them, the record's total its gap,
   and stamped no earlier than the rollout began), else the rollout's cursor moved on by the
   record's total; and each token_count's last usage where its running total moved, by that running
   total, which places the cursor, so a token_count two rollouts of one conversation both hold
   counts once; each with the :at of its line. Which of the two counts a response is decided over
   the whole conversation, by place and never by equal counts (`codex-points`)."
  [acc o ord path]
  (let [ty (get o "type")
        p (let [p (get o "payload")] (if (map? p) p {}))
        ts (epoch-ms (get o "timestamp"))
        mid (or (let [i (get p "id")] (when (string? i) i)) [ty (get p "type") ts])
        usage? (or (= "token_usage_record" ty) (and (= "event_msg" ty) (= "token_count" (get p "type"))))
        info (when (and (= "event_msg" ty) (= "token_count" (get p "type"))) (get p "info"))
        tt (when (map? info) (get-in info ["total_token_usage" "total_tokens"]))
        ks ["input_tokens" "cached_input_tokens" "cache_write_input_tokens" "output_tokens"]
        ;; What the line before told of the line after lasts one line: every line, whatever
        ;; path it takes below, starts with both expired — a token_count's match, which only
        ;; the record right after it may take (`pend`), and a record with no response id,
        ;; which only its copy right after it repeats (`last-rec`). Only the same running
        ;; total told again keeps its match for the line after it.
        pend (:pending acc)
        last-rec (:last-record acc)
        acc (cond-> (assoc acc
                           :pending (when (and (some? (count-of tt)) (= (count-of tt) (:last-total acc))) pend)
                           :last-record nil)
              (and ts (nil? (:started acc))) (assoc :started ts)
              (and ts (not usage?) (#{"response_item" "event_msg"} ty)) (update :times earliest mid ts)
              ;; a time, a usage or a count the line carries that does not read leaves the
              ;; conversation's figures short: the line is marked, not taken as read
              ;; (any line's time: the first one read is where the rollout began, which tells a
              ;; replayed token_count from its own)
              (or (and (nil? ts) (some? (get o "timestamp")))
                  (and (= "turn_context" ty) (some? (get p "model")) (not (string? (get p "model"))))
                  (and (= "token_usage_record" ty)
                       (let [u (get p "usage")] (or (not (map? u)) (unread-counts? u ks) (nil? (record-total u)))))
                  (and (some? info) (not (map? info)))
                  ;; a running total that does not read leaves its response unplaced and uncounted
                  (and (map? info) (nil? (count-of tt)))
                  (and (some? tt) (not= tt (:last-total acc))
                       (let [u (get info "last_token_usage")] (or (not (map? u)) (unread-counts? u ks)))))
              (bad-line ord))]
    (cond
      (= "session_meta" ty)
      (-> acc
          (update :id #(or % (get p "id") (get p "session_id")))
          (update :cwd #(or % (let [c (get p "cwd")] (when (and (string? c) (not (str/blank? c))) c))))
          ;; how it was started: "exec" for a headless `codex exec`, else a person's terminal's
          (update :source #(or % (let [c (get p "source")] (when (string? c) c)))))

      (= "turn_context" ty)
      (cond-> acc (string? (get p "model")) (-> (assoc :model (get p "model"))
                                                (update :first-model #(or % (get p "model")))))

      (= "token_usage_record" ty)
      (let [u (get p "usage")
            rid (get p "response_id")]
        (if (map? u)
          (cond
            ;; a response's record again: the same response, at the place it already holds
            (and rid (contains? (:records acc) rid))
            (update-in acc [:records rid] merge-usage (assoc (codex-usage u (:model acc)) :at ts))
            ;; a record with no response id written again, line for line: the same record
            (and (nil? rid) (= [(get o "timestamp") u] last-rec))
            (assoc acc :last-record last-rec)
            :else
            ;; a response is where the running total stands once it is spent: the token_count
            ;; just before it, when it is that response's — nothing between them, and its gap the
            ;; record's own total — else the cursor moved on by the record's total
            (let [total (record-total u)
                  {:keys [tt gap]} pend
                  pos (if (and tt total (= gap total)) tt (when (and total (:cursor acc)) (+ (:cursor acc) total)))]
              (-> acc
                  ;; one with no place is a response of its own, by its line
                  (update-in [:records (or rid (if pos (str "@" pos) [path ord]))] merge-usage
                             (assoc (codex-usage u (:model acc)) :at ts :pos pos))
                  ;; placed before its rollout told any running total: where the rollout began
                  ;; in the conversation it cannot tell
                  (cond-> (nil? (:last-total acc)) (assoc :unplaced true))
                  (assoc :cursor (if (and tt total (= gap total)) (:cursor acc) pos)
                         :last-record [(get o "timestamp") u]))))
          acc))

      (and (= "event_msg" ty) (= "token_count" (get p "type")) (map? (get p "info")))
      (let [info (get p "info")
            tt (count-of (get-in info ["total_token_usage" "total_tokens"]))
            last-u (get info "last_token_usage")]
        (if (and (some? tt) (not= tt (:last-total acc)) (map? last-u))
          (-> acc (assoc-in [:fallback tt] (assoc (codex-usage last-u (:model acc)) :at ts)) (assoc :last-total tt)
              ;; A total the cursor already reached is a response a record before it spent, told
              ;; again. One it moves to is a response the record right after it may tell — unless
              ;; the token_count is stamped before its rollout began: a resumed rollout's copy of
              ;; an earlier one's, which places the cursor and is no response of this rollout's.
              (as-> a (if (and (:cursor acc) (<= tt (:cursor acc)))
                        (assoc a :pending nil)
                        (assoc a :cursor tt
                               :pending (when (and (:cursor acc) (or (nil? ts) (nil? (:started acc)) (>= ts (:started acc))))
                                          {:tt tt :gap (- tt (:cursor acc))})))))
          acc))

      :else acc)))

(def ^:private folds
  {:claude {:fold fold-claude :empty {:msgs {} :times {} :cwd nil}}
   :codex  {:fold fold-codex :empty {:id nil :cwd nil :source nil :model nil :records {} :fallback {} :last-total nil :times {}
                                    :started nil :cursor 0 :pending nil}}})

(defn- fold-lines
  "`acc` with every complete line of `bytes` folded in by `fold`, line ordinals from `line`; a
   line that does not parse into a record, or whose fold throws, is marked `bad-line`. Answers
   [acc consumed-bytes lines-read]: a trailing line with no newline yet is left for the next read."
  [fold acc ^bytes bytes line path]
  (let [n (alength bytes)
        end (loop [i (dec n)] (cond (neg? i) -1 (= 10 (aget bytes i)) i :else (recur (dec i))))]
    (if (neg? end)
      [acc 0 0]
      (let [text (String. bytes 0 (inc end) "UTF-8")
            lines (str/split-lines text)]
        [(reduce (fn [acc [i l]]
                   (if (str/blank? l)
                     acc
                     (let [o (try (json/parse-string l) (catch Exception _ nil))
                           ord (+ line i)]
                       (if (map? o)
                         (try (fold acc o ord path) (catch Exception _ (bad-line acc ord)))
                         (bad-line acc ord)))))
                 acc (map-indexed vector lines))
         (inc end)
         (count lines)]))))

(defn- read-from
  "The bytes of file `f` from byte `pos` on."
  ^bytes [^java.io.File f pos]
  (with-open [in (java.io.RandomAccessFile. f "r")]
    (let [len (max 0 (- (.length in) pos))
          buf (byte-array len)]
      (.seek in pos)
      (.readFully in buf)
      buf)))

(defn- tail-of
  "The up to 64 bytes of file `f` before byte `pos`: what a later read checks the file still holds
   before reading on from `pos`."
  [^java.io.File f pos]
  (let [from (max 0 (- pos 64))]
    (with-open [in (java.io.RandomAccessFile. f "r")]
      (let [buf (byte-array (- pos from))] (.seek in from) (.readFully in buf) (vec buf)))))

(def ^:private file-cache
  "What each recently read log file folded to, by path: {:size :mtime :pos :line :tail :data}. Only
   a shortcut — a file found shrunk, rewritten or uncached is folded again from its start — and
   bounded: `forget-idle!` drops a file idle past `cache-idle-ms`."
  (atom {}))

(def ^:private cache-idle-ms (* 6 60 60000))

(def ^:private cache-max 4096)

(defn- file-data
  "What `kind`'s fold makes of file `path`, whole."
  [kind path]
  (let [{:keys [fold empty]} (folds kind)
        f (java.io.File. ^String path)
        size (.length f)
        mtime (.lastModified f)
        c (get @file-cache path)]
    (if (and c (= size (:size c)) (= mtime (:mtime c)))
      (:data c)
      (let [resume? (and c (>= size (:pos c)) (pos? (:pos c))
                         (= (:tail c) (try (tail-of f (:pos c)) (catch Exception _ nil))))
            [pos line acc] (if resume? [(:pos c) (:line c) (:data c)] [0 0 empty])
            [acc consumed lines] (fold-lines fold acc (read-from f pos) line path)
            pos' (+ pos consumed)]
        (swap! file-cache assoc path {:size size :mtime mtime :pos pos' :line (+ line lines)
                                      :tail (when (pos? pos') (tail-of f pos')) :data acc})
        acc))))

(defn- forget-idle!
  "Drop every cached file unchanged since `t` − `cache-idle-ms`, and the oldest past `cache-max`."
  [t]
  (swap! file-cache
         (fn [m]
           (let [m (into {} (filter (fn [[_ v]] (> (:mtime v) (- t cache-idle-ms)))) m)]
             (if (> (count m) cache-max)
               (into {} (take cache-max (sort-by (comp - :mtime val) m)))
               m)))))

(defn- conversation-points
  "One unit's points at `t` from its messages' usages and their times: per model, each kind of
   token summed — a point for every kind and model any of `held`, the usages the unit's own files
   carry, carries, 0 where none of `usages`, those counted under it now, does, so a counter whose
   messages another unit claimed reads 0 rather than keeping its last value; no point for a kind
   and model none of `held` carries — and, where its own files hold any time (`held-ts`), its busy
   milliseconds over `ts`, the times of the messages counted under it, and its first message's
   time, labelled `dir`, the directory its log records it ran in, where one does. Each holds one
   time per message, so busy time, like tokens, counts a message once: a unit whose messages
   another claimed reads 0 busy rather than keeping its last value."
  [unit held usages held-ts ts dir t]
  (let [ts (sort ts)
        label #(or (:model %) "unknown")
        now (group-by label usages)]
    (concat
     (for [[model hs] (sort-by key (group-by label held))
           [k metric] [[:input :agent/input-tokens] [:output :agent/output-tokens]
                       [:cache-read :agent/cache-read-tokens] [:cache-write :agent/cache-write-tokens]]
           :when (some k hs)]
       (assoc (point unit metric t (reduce + 0 (keep k (get now model)))) :label model))
     (when (seq held-ts)
       [(point unit :agent/busy-ms t
               (reduce + 0 (keep (fn [[a b]] (let [g (- b a)] (when (< g busy-gap) g))) (partition 2 1 ts))))
        (cond-> (point unit :agent/first-message-ms t (apply min held-ts)) dir (assoc :label dir))]))))

(defn- changed-after?
  "Whether `p` was written at or after `since-ms`: true where its time cannot be read and it is not
   known absent, so a file a pass cannot stat is read — and its read, failing, kept unread — rather
   than left behind a watermark that pass moves on. At, too: a time is read to the millisecond, so
   a line appended in the same millisecond as the pass that last read the file is read again, at
   the cost of a re-read that counts nothing twice."
  [p since-ms]
  (let [m (.lastModified (java.io.File. (str p)))]
    ;; 0 is how File answers a time it could not read, as well as an absent file's
    (if (pos? m) (>= m since-ms) (not (presence/absent? p)))))

(defn- glob
  "The files under `root` whose path relative to it matches glob `pat`, hidden ones skipped and
   links below `root` not followed, as `fs/glob` would answer them — a link at `root` itself
   followed, which `fs/glob` reads as empty; none only where `root` is known not to exist
   (`presence/absent?`). A root that cannot be told to exist, cannot be listed or is no directory, and any
   directory under it that cannot be listed, throws, failing the pass, so its watermark is not
   moved past files it never saw — `fs/glob` skips such a directory without a word."
  [root pat]
  (when-not (presence/absent? root)
    (when-not (fs/directory? root)
      (throw (java.io.IOException. (str root " is no directory it can list"))))
    ;; walked from where a link at the root leads, links below it not followed, each path
    ;; answered under `root` as given
    (let [base (fs/real-path root)
          m    (.getPathMatcher (java.nio.file.FileSystems/getDefault) (str "glob:" pat))
          hits (transient [])]
      (fs/walk-file-tree base
                         {:pre-visit-dir (fn [d _] (if (and (not= d base) (fs/hidden? d)) :skip-subtree :continue))
                          :visit-file (fn [f _]
                                        (let [rel (.relativize base f)]
                                          (when (and (not (fs/hidden? f)) (.matches m rel))
                                            (conj! hits (str (fs/path root rel)))))
                                        :continue)
                          :visit-file-failed (fn [_ ex] (throw ex))
                          :post-visit-dir (fn [_ ex] (if ex (throw ex) :continue))})
      (persistent! hits))))

(def ^:private unread
  "The log files — transcripts, subagents' files and their .meta.json, rollouts — whose last read
   failed: each is read again at every pass until it reads, whatever its mtime, since the
   watermark a pass moves on would otherwise exclude a file that does not change again. `sample!`
   sets it, before an :agents pass, to the set its caller kept from the last pass that was kept,
   and answers what it holds after — so a pass that is not kept, or a process that restarts,
   loses no file whose read failed."
  (atom #{}))

(defn- read-logged
  "`(f)` — a read of `path` — with `path` kept in `unread` while its read fails, or while what it
   read holds lines the fold could not read whole (:bad-lines): answers what `(f)` does, or
   `fallback`'s answer when it throws."
  [path f fallback]
  (try (let [r (f)]
         ;; a file read with lines its fold could not read whole is read, and still unread
         (swap! unread (if (and (map? r) (seq (:bad-lines r))) conj disj) path)
         r)
       (catch Exception _ (swap! unread conj path) (fallback))))

(defn- last-read
  "What file `path` folded to at its last read, or `::withheld` where none is cached: a
   conversation one of whose files answers `::withheld` answers nothing this pass, since a reading
   without that file's messages would publish counters lower than those already kept, and their
   recovery's rise would be counted as new spend."
  [path]
  (if-let [c (get @file-cache path)] (:data c) ::withheld))

(defn- claude-conversations
  "Claude Code's conversations under `root` (~/.claude/projects): by session id, its transcripts —
   <project>/<id>.jsonl — and its subagents' — <project>/<id>/subagents/agent-<agent-id>.jsonl,
   each with the agent type its agent-<agent-id>.meta.json names."
  [root]
  (let [mains (for [p (glob root "*/*.jsonl")] [(str/replace (fs/file-name p) #"\.jsonl$" "") {:main [p]}])
        subs (for [p (glob root "*/*/subagents/agent-*.jsonl")
                   :let [id (-> p fs/parent fs/parent fs/file-name str)
                         agent-id (str/replace (fs/file-name p) #"^agent-|\.jsonl$" "")]]
               [id {:subagents {agent-id p}}])]
    (reduce (fn [m [id x]] (update m id #(merge-with (fn [a b] (if (map? a) (merge a b) (into a b))) % x)))
            {} (concat mains subs))))

(defn- agent-type
  "The agent type a subagent's meta file names, else \"unknown\" — or `::withheld` where the meta
   file is there and does not read: naming its unit \"unknown\" meanwhile would move its counted
   spend to another unit and back."
  [path]
  (let [meta-path (str/replace path #"\.jsonl$" ".meta.json")]
    (or (when-not (presence/absent? meta-path)
          (read-logged meta-path
                       #(let [t (get (json/parse-string (slurp meta-path)) "agentType")]
                          (when (and (string? t) (not (str/blank? t))) t))
                       (constantly ::withheld)))
        "unknown")))

(def ^:private conversation-metric
  {:agent/input-tokens :agent/conversation-input-tokens :agent/output-tokens :agent/conversation-output-tokens
   :agent/cache-read-tokens :agent/conversation-cache-read-tokens
   :agent/cache-write-tokens :agent/conversation-cache-write-tokens
   :agent/busy-ms :agent/conversation-busy-ms})

(defn- with-conversation-totals
  "`pts`, one conversation's points at `t`, with the conversation's totals under its `unit`: each
   kind of token over every unit and model the points carry, and their busy ms — what the
   conversation spent, whichever unit or model a message is counted under at this pass, so a
   message whose unit or model changes between passes moves within the totals and never adds to
   them."
  [unit pts t]
  (when (seq pts)
    (concat pts
            (for [gm (sort-by str (set (vals conversation-metric)))]
              (point unit gm t (reduce + 0 (keep #(when (= gm (conversation-metric (:metric %))) (:v %)) pts)))))))

(defn- claude-points
  "One Claude conversation's points at `t`: each message its copies in all of the conversation's
   files merged by id (`merge-usage`), then handed to one unit — the first subagent, by agent id,
   whose file holds its id, and the parent only when none does. Nothing, where one of its files or
   a subagent's meta file does not read and has no last reading (`last-read`, `agent-type`)."
  [id {:keys [main subagents]} t]
  (let [read (fn [p] (read-logged p #(file-data :claude p)
                                  ;; a file that does not read this pass is read as it last did, so the
                                  ;; messages it holds are not handed to another unit for a pass
                                  #(last-read p)))
        subs (vec (for [[agent-id p] (sort-by key subagents)]
                    [agent-id (agent-type p) (read p)]))
        mains (vec (keep read main))]
    (when-not (some #{::withheld} (concat mains (mapcat rest subs)))
      (let [;; Every copy of a message, in any of the conversation's files, is merged by its id
            ;; before the message is handed to a unit, so the most complete copy's usage and the
            ;; earliest time are what each unit counts, wherever they were read.
            ds   (concat (keep #(nth % 2) subs) mains)
            all  (apply merge-with merge-usage {} (map :msgs ds))
            all-t (apply merge-with min {} (map :times ds))
            ;; A message's time goes where its usage goes: to the first subagent holding its id, and
            ;; to the parent only when no subagent does — so busy time, like tokens, counts it once.
            [sub-units claimed claimed-t]
            (reduce (fn [[acc claimed claimed-t] [agent-id type d]]
                      (if d
                        (let [ids  (keys (:msgs d))
                              tids (keys (:times d))
                              mine (remove claimed ids)
                              mine-t (remove claimed-t tids)]
                          [(conj acc [(subagent-unit :claude id type agent-id)
                                      (vals (select-keys all ids)) (vals (select-keys all mine))
                                      (vals (select-keys all-t tids)) (vals (select-keys all-t mine-t)) nil])
                           (into claimed mine)
                           (into claimed-t mine-t)])
                        [acc claimed claimed-t]))
                    [[] #{} #{}] subs)
            main-ids  (distinct (mapcat (comp keys :msgs) mains))
            main-tids (distinct (mapcat (comp keys :times) mains))
            units (cond-> sub-units
                    (seq mains) (conj [(conversation-unit :claude id)
                                       (vals (select-keys all main-ids)) (vals (select-keys all (remove claimed main-ids)))
                                       (vals (select-keys all-t main-tids)) (vals (select-keys all-t (remove claimed-t main-tids)))
                                       (some :cwd mains)]))]
        (with-conversation-totals (conversation-unit :claude id)
          (mapcat (fn [[unit held usages held-ts ts dir]] (conversation-points unit held usages held-ts ts dir t)) units)
          t)))))

(defn- project-dir-name
  "The directory name Claude Code keeps the transcripts of conversations run in `dir` under: the
   path with every character but a letter or digit written `-`."
  [dir]
  (str/replace (str dir) #"[^A-Za-z0-9]" "-"))

(defn- transcript-conversation
  "The conversation a transcript file under a project directory is of: its own name for a
   conversation's, its parent's for a subagent's (`<conversation>/subagents/agent-*.jsonl`)."
  [root f]
  (let [rel (str (fs/relativize root f))]
    (first (str/split (str/replace rel #"\.jsonl$" "") #"/"))))

(defn ^{:malli/schema [:=> [:cat :string [:sequential :string] [:maybe :int] [:? [:maybe :int]]]
                       [:map-of :string [:map-of :string [:map-of :keyword :int]]]]}
  dir-conversations
  "The tokens each Claude Code conversation run in any of `dirs` spent from `since-ms` on (every
   one, where it is nil) and before `until-ms` (where one is given), by the conversation's id — its transcript's name — then model and kind,
   read from the transcripts under `claude-root` (~/.claude/projects), a subagent's under its
   parent conversation: each message once, by its id, at its earliest time, as the :agents pass
   counts it, under the first conversation that holds it. A directory none ran in spends nothing;
   a file that does not read costs only its own messages."
  [claude-root dirs since-ms & [until-ms]]
  (let [files (for [d (distinct dirs)
                    :let [root (str (fs/path claude-root (project-dir-name d)))]
                    :when (fs/directory? root)
                    f (concat (try (glob root "*.jsonl") (catch Exception _ nil))
                              (try (glob root "*/subagents/agent-*.jsonl") (catch Exception _ nil)))]
                [(transcript-conversation root f) f])
        by-conv (reduce (fn [acc [conv f]]
                          (if-let [d (try (file-data :claude f) (catch Exception _ nil))] (update acc conv (fnil conj []) d) acc))
                        (sorted-map) files)
        times (apply merge-with min {} (map :times (mapcat val by-conv)))]
    (first
     (reduce-kv
      (fn [[acc seen] conv ds]
        (let [msgs (apply merge-with merge-usage {} (map :msgs ds))
              ids  (remove seen (keys msgs))
              toks (reduce (fn [t id]
                             (let [u (get msgs id)]
                               (if (or (and since-ms (< (get times id Long/MAX_VALUE) since-ms))
                                       (and until-ms (>= (get times id 0) until-ms)))
                                 t
                                 (update t (or (:model u) "unknown")
                                         #(merge-with + (or % {}) (into {} (keep (fn [k] (when-let [v (get u k)] [k v]))) token-kinds))))))
                           {} ids)]
          [(cond-> acc (seq toks) (assoc conv toks)) (into seen ids)]))
      [{} #{}] by-conv))))

(defn- tally
  "Usages `us` summed by model — `first-model` for one that names none — and kind."
  [us first-model]
  (reduce (fn [t u]
            (update t (or (:model u) first-model "unknown")
                    #(merge-with + (or % {}) (into {} (keep (fn [k] (when-let [v (get u k)] [k v]))) token-kinds))))
          {} us))

(defn- codex-tally
  "What the rollouts one Codex conversation wrote (`ds`, `file-data` of each) spent on responses
   `in?` keeps, by model and kind: each response once, by its record where one stands at its place
   in the running total and by its token_count otherwise."
  [ds in?]
  (let [records  (apply merge-with merge-usage {} (map :records ds))
        covered  (set (keep :pos (vals records)))
        fallback (vals (apply dissoc (apply merge-with (fn [a b] (if (< (or (:at b) Long/MAX_VALUE) (or (:at a) Long/MAX_VALUE)) b a))
                                            {} (map :fallback ds))
                              covered))]
    (tally (filter in? (concat (vals records) fallback)) (some :first-model ds))))

(def ^:private rollout-id-re
  #"([0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12})\.jsonl$")

(defn- codex-conversations
  "Codex's conversations under `root` (~/.codex/sessions): its rollout files, by the session id
   their names end in."
  [root]
  (group-by (fn [p] (or (second (re-find rollout-id-re p)) (str/replace (fs/file-name p) #"\.jsonl$" "")))
            (glob root "**/rollout-*.jsonl")))

(defn ^{:malli/schema [:=> [:cat :string [:sequential :string] [:maybe :int] [:? [:maybe :int]]]
                       [:map-of :string [:map-of :string [:map-of :keyword :int]]]]}
  dir-codex-conversations
  "The tokens each interactive Codex conversation run in any of `dirs` spent from `since-ms` on
   (every one, where it is nil) and before `until-ms` (where one is given), by the conversation's
   id, then model and kind, read from the rollouts under `codex-root` (~/.codex/sessions) — a
   person's terminal Codex, whose conversation is named only once it runs, so its chat records no
   id for it [session-row]. A rollout its session_meta says `codex exec` started is a headless
   Job's, counted on that Job's row alone, and is never one of these. Each response once, by its
   record where one stands at its place in the running total and by its token_count otherwise, as
   `codex-points` counts it; a rollout not written since `since-ms` spends nothing in the window
   and is not read; a file that does not read costs only itself."
  [codex-root dirs since-ms & [until-ms]]
  (let [dirs  (set (map str dirs))
        files (when (and (seq dirs) (fs/directory? codex-root))
                (for [f (try (glob codex-root "**/rollout-*.jsonl") (catch Exception _ nil))
                      :when (or (nil? since-ms)
                                (>= (.lastModified (java.io.File. (str f))) (long since-ms)))
                      :let [d (try (file-data :codex (str f)) (catch Exception _ nil))]
                      :when (and d (contains? dirs (:cwd d)) (some? (:source d)) (not= "exec" (:source d)))]
                  d))
        in?   (fn [{:keys [at]}] (not (or (and since-ms (< (or at Long/MAX_VALUE) since-ms))
                                          (and until-ms (>= (or at 0) until-ms)))))]
    (reduce-kv
     (fn [acc id ds]
       (let [toks (codex-tally ds in?)]
         (cond-> acc (seq toks) (assoc id toks))))
     {} (group-by :id (filter :id files)))))

(defn- file-data-whole
  "What `file-data` makes of file `path`, throwing where that is not all the file holds: a line
   the fold could not read whole (:bad-lines), or a last one no newline ends, may carry spend no
   figure would show."
  [kind path]
  (let [d (file-data kind path)
        c (get @file-cache path)]
    (when (or (seq (:bad-lines d)) (nil? c) (< (:pos c) (:size c)))
      (throw (ex-info "a transcript holds lines that do not read" {:path path :lines (:bad-lines d)})))
    d))

(defn ^{:malli/schema [:=> [:cat :string :string :string [:maybe :int]]
                       [:map-of :string [:map-of :keyword :int]]]}
  conversation-tokens
  "What conversation `id` spent from `since-ms` on (every message, where it is nil), by model and
   kind, read from its transcript: a Claude Code conversation's under `claude-root`
   (~/.claude/projects), its subagents' with it, else a Codex conversation's rollouts under
   `codex-root` (~/.codex/sessions), `codex exec`'s among them — each message once, by its id, at
   its earliest time, as the :agents pass counts it. A conversation resumed by a later call is one
   transcript, so `since-ms` is what tells that call's messages from those before it. {} where the
   host holds no transcript of it, and for an id that is not a conversation's — a UUID, as both
   providers name theirs. Throws where a transcript the host holds does not read whole — a file that
   fails, a line in it that does not read, whose time, and so whose call, is not known either, or a
   later rollout that cannot say which of its responses an earlier one holds: what it spent is then
   unknown, never nothing and never the part that read."
  [claude-root codex-root id since-ms]
  (if-not (re-matches #"[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}" (str id))
    {}
    (let [after? (fn [at] (or (nil? since-ms) (>= (or at Long/MAX_VALUE) since-ms)))
          ;; one file per project directory at most, so each is looked for, not the tree walked
          claude (keep #(file-data-whole :claude (str %))
                       (when (fs/directory? claude-root)
                         (for [d (fs/list-dir claude-root)
                               :when (fs/directory? d)
                               f (cons (fs/path d (str id ".jsonl"))
                                       (let [sub (fs/path d id "subagents")]
                                         (when (fs/directory? sub) (fs/glob sub "agent-*.jsonl"))))
                               :when (fs/regular-file? f)]
                           f)))]
      (if (seq claude)
        (let [times (apply merge-with min {} (map :times claude))
              msgs  (apply merge-with merge-usage {} (map :msgs claude))]
          (tally (for [[mid u] msgs :when (after? (get times mid))] u) nil))
        (let [ds (mapv #(file-data-whole :codex (str %))
                       (when (fs/directory? codex-root)
                         (sort (glob codex-root (str "**/rollout-*" id ".jsonl")))))]
          (when (some :unplaced (rest ds))
            (throw (ex-info "a later rollout does not place its responses" {:conversation id})))
          (codex-tally ds #(after? (:at %))))))))

(defn- codex-points
  "One Codex conversation's points at `t`, from the union of its rollouts' usage: each response
   record once by its id, and each token_count once by its running total; then each response once,
   by its record where one stands at its place in the running total — a token_count whose total is
   a record's position (`fold-codex`) is that record's response — and by its token_count otherwise,
   so a response one rollout holds as a token_count and another as a record counts once, and two
   responses that spent the same counts count twice. Nothing, where one of its rollouts does not
   read and has no last reading (`last-read`). A rollout after the first that placed a record
   before telling any running total cannot say which of its responses an earlier rollout holds,
   so it is kept unread: its conversation's figures say they may be short or over."
  [key paths t]
  (let [rd (map (fn [p] [p (read-logged p #(file-data :codex p) #(last-read p))]) (sort paths))
        _ (doseq [[p d] (rest (filter second rd)) :when (and (map? d) (:unplaced d))] (swap! unread conj p))
        ds (vec (keep second rd))
        id (or (some :id ds) key)
        ;; A usage no turn_context preceded is labelled the conversation's first model — fixed
        ;; once known, so a later model never relabels it and leaves its earlier label's counter
        ;; standing.
        first-model (some :first-model ds)
        fill #(update % :model (fn [m] (or m first-model)))
        records (apply merge-with merge-usage {} (map :records ds))
        covered (set (keep :pos (vals records)))
        fallback (vals (apply dissoc
                              (apply merge-with (fn [a b] (if (< (or (:at b) Long/MAX_VALUE) (or (:at a) Long/MAX_VALUE)) b a))
                                     {} (map :fallback ds))
                              covered))]
    (when (and (seq ds) (not-any? #{::withheld} ds))
      (let [held (concat (vals records) (mapcat (comp vals :fallback) ds))
            ;; One time per response, as its tokens are counted: each record's and each uncovered
            ;; token_count's :at — a covered one's is its record's, a repeated total's its first —
            ;; beside every other line's, by what names it.
            times (concat (vals (apply merge-with min {} (map :times ds)))
                          (keep :at (concat (vals records) fallback)))]
        ;; held: every usage the rollouts carry, covered token_counts included, and each one no
        ;; model named under "unknown" too, so a label a pass counted under reads 0 when its
        ;; usage is counted under another.
        (with-conversation-totals (conversation-unit :codex id)
          (conversation-points (conversation-unit :codex id)
                               (concat (map fill held) (filter (comp nil? :model) held))
                               (map fill (concat (vals records) fallback))
                               times times (some :cwd ds) t)
          t)))))

(defn ^{:malli/schema [:=> [:cat [:map [:claude {:optional true} :string] [:codex {:optional true} :string]]
                            [:maybe :int] :int]
                       [:vector :Point]]}
  agent-points
  "The agent conversations' points at `t`, read from the provider logs under `roots` — {:claude
   <Claude Code's projects directory> :codex <Codex's sessions directory>}, either absent. Every
   conversation one of whose files was written at or after `since-ms` (all, where it is nil) is read whole,
   and answers its full-life figures as of the pass: per unit — the conversation, and each of its
   subagents as a unit of its own — cumulative input, output, cache-read and cache-write tokens
   labelled by model, cumulative busy ms and the first message's time. A conversation none of
   whose files was written at or after `since-ms` answers nothing: its last figures are already kept —
   unless one of them failed its last read, which is read again at every pass until it reads. One point under
   `agent-pass` marks that the pass ran, its value `t`, so the pass's own time survives a bucket
   flooring the point's :t. Every point is stamped `t`. Each Claude message counts once
   by its message id across the conversation's files, and a counter a unit's own files carry is
   answered every time the unit is, 0 where its messages are another unit's; a line that does not
   read costs only its own figures, and keeps its file unread (`read-logged`), and a file that does
   not read this pass is read as it last did."
  [{:keys [claude codex]} since-ms t]
  (let [;; a file written after the last pass's time, or whose last read failed
        changed? (fn [paths] (or (nil? since-ms) (some #(or (contains? @unread %) (changed-after? % since-ms)) paths)))
        claude-pts (when claude
                     (for [[id {:keys [main subagents] :as c}] (sort-by key (claude-conversations claude))
                           :when (changed? (concat main (vals subagents)
                                                     ;; a subagent's agent type, in its unit's name, is read
                                                     ;; from its meta file: one arriving late changes it
                                                     (map #(str/replace % #"\.jsonl$" ".meta.json") (vals subagents))))
                           p (claude-points id c t)]
                       p))
        codex-pts (when codex
                    (for [[k paths] (sort-by key (codex-conversations codex))
                          :when (changed? paths)
                          p (codex-points k paths t)]
                      p))
        pts (conj (into (vec claude-pts) codex-pts) (point pass-unit :agent/pass t t))]
    (forget-idle! t)
    (swap! unread (fn [ps] (into #{} (remove presence/absent?) ps)))
    pts))

;; ── the live pass ────────────────────────────────────────────────────────────

(def ^:private tool-limits
  "How long one call of each tool `sample!` starts may run before it is killed and answers
   nothing: df on every :fast pass, jstat twice per JVM, psql once per cluster, du once per
   directory. A call that overruns costs that call's points alone — never the pass, never another
   unit's points — sysctl, vm_stat, launchctl and ps read a macOS host's figures on its :fast
   pass, and launchctl its services' JVMs on its :jvm pass — and, since a pass's calls run at once (`concurrently`), holds its pass up by at
   most its limit however many of them hang: a :fast pass, whose only tool is df, ends within 5 s
   of its reads, a :dirs pass within du's 300 s, so the downsample after a :fast pass and the
   store's hold deadline never wait on a hung tool."
  {"df" 5000 "jstat" 10000 "psql" 10000 "du" 300000 "sysctl" 5000 "vm_stat" 5000 "launchctl" 5000 "ps" 5000})

(defn- run
  "A tool's stdout, or nil when it cannot start, outruns `limit-ms` — it and every process it
   started are then killed — or, unless `partial-ok?` and it wrote some, exits non-zero. `env` is
   laid over this process's environment; a nil value removes the key."
  [argv & [{:keys [env partial-ok? limit-ms]}]]
  (try
    (let [r (launch/call! (mapv str argv) {:timeout-ms (long (or limit-ms 10000)) :env env})]
      (when (and (:exit r)
                 (or (zero? (:exit r)) (and partial-ok? (not (str/blank? (:out r))))))
        (:out r)))
    (catch Exception _ nil)))

(defn- concurrently
  "`f` over every `x` at once, answered in order. A pass's tool calls run this way, each under its
   own limit, so the pass waits on its slowest call rather than the sum of them: however many
   calls hang, a pass ends within its longest tool limit."
  [f xs]
  (mapv deref (mapv #(future (f %)) xs)))

(defn- tool
  "A tool's path: on PATH, else the newest Postgres install's bin (for psql)."
  [name]
  (or (some-> (fs/which name) str)
      (let [g (fn [root pat] (try (when (fs/directory? root) (fs/glob root pat)) (catch Exception _ nil)))]
        (some->> (concat (g "/usr/lib/postgresql" (str "*/bin/" name))
                         (g "/opt/homebrew/opt" (str "postgresql*/bin/" name)))
                 (map str) sort last))))

(defn- cgroup-unit
  "The unit a process in cgroup path `cg` belongs to: the deepest component of the path that is a
   scope or service unit — a process in a child cgroup of a scope is the scope's — or nil where the
   path holds none."
  [cg]
  (last (filter #(re-find #"\.(?:scope|service)$" %) (str/split (str cg) #"/"))))

(defn- named-dirs
  "The nido directories whose size a :dirs pass reads: every directory directly under the nido
   home."
  [home-dir]
  (sort (map str (filter fs/directory? (try (fs/list-dir home-dir) (catch Exception _ []))))))

(defn ^{:malli/schema [:=> [:cat [:enum :fast :jvm :pg :dirs :agents]
                            [:map [:db-user-by-home {:optional true} [:map-of :string :string]]
                             [:tool-limits-ms {:optional true} [:map-of :string :int]]]]
                       [:or [:map [:kind [:enum :fast :jvm :pg :dirs :agents]] [:at :int] [:covered [:set :string]] [:points [:vector :Point]]]
                        [:map [:failed [:enum :fast :jvm :pg :dirs :agents]] [:at :int] [:why :string]]]]}
  sample!
  "Read the live host for one kind of pass — :fast (host and units), :jvm, :pg, :dirs or :agents — as
   {:kind :at :covered :points}: for a :fast pass :covered is every nido unit its complete walk of
   the cgroup tree found; for another the units, clusters or directories it read. A pass it could
   not read answers {:failed kind :at :why}. A :pg pass reads each cluster whose postmaster runs in a
   nido unit, its home and id read off the data directory that postmaster was started on
   (`cluster-parts`) — logging in as the :db-user
   `:db-user-by-home` hands for that home (`pg-login`); it reads no session state. Every tool call
   runs under its tool's limit (`tool-limits`, overridden per tool by `:tool-limits-ms`) and one
   that overruns is killed and costs only the points that call would have read. An :agents pass
   reads the conversations changed after `:since-ms` (every one, where it is nil) under
   `:agent-roots` — by default ~/.claude/projects and ~/.codex/sessions — through `agent-points`,
   covering every unit it answers a point of; it reads again, whatever their mtime, the files
   `:unread` names — those whose read had failed as of the last pass its caller kept — and answers
   as :unread the files whose read still fails, for its caller to keep once it keeps the pass.
   `:proc-root`, `:cgroup-root` and `:home` default to the host's own. A :fast pass on a host with
   no cgroup tree (macOS) reads every live Enclosure through the Enclosure port instead, each under
   its id (`enclosure-points`); one handed a `:cgroup-root` walks that tree alone. A host with no
   /proc (macOS) also reads its load and memory from sysctl and vm_stat (`darwin-host-points`)
   and each running launchd `dev.nido.*` service under its label (`service-points`), and its :jvm
   pass reads those services' own processes."
  [pass {:keys [db-user-by-home proc-root cgroup-root home tool-limits-ms agent-roots since-ms]
         :or {proc-root "/proc" cgroup-root "/sys/fs/cgroup"} :as opts}]
  (let [t (System/currentTimeMillis)
        home (or home (str (core/nido-home)))
        limits (merge tool-limits tool-limits-ms)
        call (fn [tool-name argv & [opts]] (run argv (assoc opts :limit-ms (limits tool-name))))]
    (try
      (case pass
        :fast
        (let [units (unit-census cgroup-root)
              df (or (call "df" [(or (tool "df") "df") "-Pk" home]) "")
              ;; No cgroup tree to walk (macOS): the Enclosures nido placed are read through the
              ;; Enclosure port, each under its id.
              encs (when (and (nil? (:cgroup-root opts)) (not (fs/directory? cgroup-root)))
                     (let [l (enclosure/live launch/call!)]
                       (when-let [why (:why l)] (throw (ex-info (str "the live Enclosures could not be listed: " why) {})))
                       (into {} (keep (fn [id] (let [u (enclosure/sample launch/call! id)]
                                                 (when (:usage u) [id (:usage u)]))))
                             (:live l))))
              darwin? (and (nil? (:cgroup-root opts)) (not (fs/directory? proc-root)))
              ;; No /proc (macOS): the host is read from sysctl and vm_stat, and nido's launchd
              ;; services from launchctl and ps, each under its label.
              [darwin-host svcs svc-points]
              (when darwin?
                (let [[la sw ms vm lc] (concurrently #(call (first %) (second %))
                                                     [["sysctl" ["/usr/sbin/sysctl" "-n" "vm.loadavg"]]
                                                      ["sysctl" ["/usr/sbin/sysctl" "-n" "vm.swapusage"]]
                                                      ["sysctl" ["/usr/sbin/sysctl" "-n" "hw.memsize"]]
                                                      ["vm_stat" ["/usr/bin/vm_stat"]]
                                                      ["launchctl" ["/bin/launchctl" "list"]]])
                      svcs (launchd-services (str lc))
                      ps (when (seq svcs)
                           (call "ps" (into ["/bin/ps" "-o" "pid=,rss=,%cpu=" "-p"]
                                            [(str/join "," (vals svcs))])))]
                  [(darwin-host-points (str la) (str sw) (str ms) (str vm) t
                                       ;; what the processors measured, as the admission gate
                                       ;; reads it: macOS's load average counts more than
                                       ;; CPU-runnable work
                                       (admission/measured-cpu-busy (.availableProcessors (Runtime/getRuntime))))
                   svcs
                   (service-points svcs (str ps) t)]))
              covered (-> (set (keys units)) (into (keys encs)) (into (keys svcs)))]
          {:kind :fast :at t :covered covered
           :points (-> (host-points proc-root cgroup-root df t)
                       (into darwin-host)
                       (into (unit-points units proc-root t))
                       (into (enclosure-points encs t))
                       (into svc-points)
                       (into (core-readings home covered t)))})

        :jvm
        (let [jstat (tool "jstat")
              ;; No /proc (macOS): the JVMs read are nido's launchd services' own processes, each
              ;; under its label; jstat answers nothing for a service that is not a JVM (bb).
              darwin-pids (when-not (fs/directory? proc-root)
                            (map (fn [[label pid]] [label pid])
                                 (launchd-services (str (call "launchctl" ["/bin/launchctl" "list"])))))
              jvms (->> (if darwin-pids
                          (map (fn [[label pid]] {:label label :pid pid}) darwin-pids)
                          (java-pids proc-root))
                        (keep (fn [pid]
                                (if (map? pid)
                                  [(:label pid) (:pid pid)]
                                  (when-let [unit (cgroup-unit (some->> (read-text (str proc-root "/" pid "/cgroup"))
                                                                      (re-find #"(?m)^0::(.*)$") second))]
                                    [unit pid]))))
                        (concurrently
                         (fn [[unit pid]]
                           (when jstat
                             (let [[gc snap] (concurrently
                                              #(call "jstat" %)
                                              [[jstat "-gc" (str pid)]
                                               [jstat "-J-Djstat.showUnsupported=true" "-snap" (str pid)]])]
                               {:unit unit :pid pid :jstat-out (str gc "\n" snap)}))))
                        (filterv some?))
              points (jvm-points proc-root jvms t)]
          {:kind :jvm :at t :covered (set (map :unit (remove #(#{:jvm/live-count} (:metric %)) points)))
           :points points})

        :pg
        (let [psql (or (tool "psql") "psql")
              reads (->> (for [[unit dir] (unit-census cgroup-root)
                               ;; A class slice holds every cluster under it: each is read as
                               ;; the unit it runs in, never twice.
                               :when (not (class-slices unit))
                               :let [parts (cluster-parts dir proc-root)]
                               :when parts
                               :let [login (pg-login home parts db-user-by-home psql)]
                               :when login]
                           [unit login])
                         (concurrently
                          (fn [[unit login]]
                            (when-let [out (call "psql" (:argv login) {:env (:env login)})]
                              [unit (pg-points unit out t)])))
                         (filterv some?))]
          {:kind :pg :at t :covered (set (map first reads)) :points (vec (mapcat second reads))})

        :dirs
        ;; One du per directory, so a directory du hangs on costs that directory's point alone —
        ;; every one of them hanging included: the pass still appends, with those points missing.
        ;; Only a host with no du to run fails it.
        (if-let [du (tool "du")]
          (let [dirs (named-dirs home)
                outs (concurrently #(call "du" [du "-sk" %] {:partial-ok? true}) dirs)
                points (dir-points (filterv second (map vector dirs outs)) t)]
            {:kind :dirs :at t :covered (set (map :unit points)) :points points})
          {:failed :dirs :at t :why "no du on PATH"})

        :agents
        (let [user-home (System/getProperty "user.home")
              roots (or agent-roots {:claude (str (fs/path user-home ".claude" "projects"))
                                     :codex (str (fs/path user-home ".codex" "sessions"))})
              _ (when (contains? opts :unread) (reset! unread (set (:unread opts))))
              points (agent-points roots since-ms t)]
          {:kind :agents :at t :covered (set (map :unit points)) :points points :unread @unread}))
      (catch Exception e
        {:failed pass :at t :why (str (.getSimpleName (class e)) ": " (ex-message e))}))))
