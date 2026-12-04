(ns nido.metrology.sample
  "Read the host, nido's units, their JVMs, Postgres clusters and named directories as Points.

   A Point is one measured value of a unit: {:unit :metric :t :v}, with :partial true where its
   source misses part of what it counts, and a :label where the unit holds several of what the
   metric measures — a JVM's pid, a database's name — so each is a series of its own. Its unit is a unit name (a scope or service unit),
   \"host\", a block device or a named directory — never a session, run or workstream: owners are
   decoded only through `nido.platform.process/scope-owner`, by whoever reads the series. A counter
   is stored as the cumulative value read; which a metric is lives in `metric-catalog`.

   HIDES where each figure comes from and how its text is parsed: /proc's stat, loadavg, meminfo,
   vmstat, diskstats, pressure, file-nr and per-pid io and comm; cgroup v2's memory, cpu, pids, io,
   pressure, memory.events and cgroup.controllers files; df's, jstat's, psql's and du's output — and which units
   exist, discovered from the cgroup tree at each pass. Every reader is a pure function of the
   roots and captured outputs it is handed, so a fixture tests it; `sample!` alone reads the live
   host and runs the tools, each call under a time limit. A figure with no source — a tool call
   killed at its limit among them — yields no point, never a zero."
  (:require
   [babashka.fs :as fs]
   [babashka.process :as p]
   [clojure.string :as str]
   [nido.platform.core :as core]
   [nido.platform.process :as proc]))

;; ── the catalog ──────────────────────────────────────────────────────────────

(def ^:private catalog
  {:host/cpu-user-seconds      {:layer :host :kind :counter :uom "s" :source "/proc/stat `cpu` line: user + nice, in USER_HZ (1/100 s)"}
   :host/cpu-system-seconds    {:layer :host :kind :counter :uom "s" :source "/proc/stat `cpu` line: system + irq + softirq, in USER_HZ"}
   :host/cpu-iowait-seconds    {:layer :host :kind :counter :uom "s" :source "/proc/stat `cpu` line: iowait, in USER_HZ"}
   :host/cpu-idle-seconds      {:layer :host :kind :counter :uom "s" :source "/proc/stat `cpu` line: idle, in USER_HZ"}
   :host/load1                 {:layer :host :kind :gauge :uom "runnable tasks" :source "/proc/loadavg field 1"}
   :host/load5                 {:layer :host :kind :gauge :uom "runnable tasks" :source "/proc/loadavg field 2"}
   :host/load15                {:layer :host :kind :gauge :uom "runnable tasks" :source "/proc/loadavg field 3"}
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
   :jvm/heap-used-bytes        {:layer :jvm :kind :gauge :uom "bytes" :label "the JVM's pid" :source "jstat -gc columns S0U + S1U + EU + OU (KiB) × 1024, of one JVM"}
   :jvm/heap-capacity-bytes    {:layer :jvm :kind :gauge :uom "bytes" :label "the JVM's pid" :source "jstat -gc columns S0C + S1C + EC + OC (KiB) × 1024, of one JVM"}
   :jvm/metaspace-used-bytes   {:layer :jvm :kind :gauge :uom "bytes" :label "the JVM's pid" :source "jstat -gc column MU (KiB) × 1024, of one JVM"}
   :jvm/gc-seconds             {:layer :jvm :kind :counter :uom "s" :label "the JVM's pid" :source "jstat -gc column GCT, of one JVM"}
   :jvm/threads                {:layer :jvm :kind :gauge :uom "threads" :label "the JVM's pid" :source "jstat -snap java.threads.live, of one JVM"}
   :jvm/live-count             {:layer :jvm :kind :gauge :uom "processes" :source "processes under /proc whose comm is java (unit \"host\")"}
   :pg/db-size-bytes           {:layer :pg :kind :gauge :uom "bytes" :label "the database's name" :source "psql catalog query: pg_database_size of each connectable database, its name hex-encoded"}
   :pg/connections             {:layer :pg :kind :gauge :uom "backends" :source "psql catalog query: count(*) from pg_stat_activity"}
   :pg/max-connections         {:layer :pg :kind :gauge :uom "backends" :source "psql catalog query: current_setting('max_connections')"}
   :dir/size-bytes             {:layer :dir :kind :gauge :uom "bytes" :source "du -sk of the directory, one call each: the KiB it opens with × 1024"}})

(defn ^{:malli/schema [:=> [:cat] :map]}
  metric-catalog
  "Every metric: its layer (:host, :unit, :jvm, :pg or :dir), whether it is a :counter or a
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

(defn ^{:malli/schema [:=> [:cat :string] [:map-of :string :string]]}
  unit-census
  "Every nido unit's cgroup under `cgroup-root`, as {unit-name dir}: nido.slice's nido-jobs.slice
   and nido-sessions.slice themselves and each cgroup directly under them, and each nido-*.service
   a user manager runs. A slice is a unit of its own because what it counts outlives the scopes
   under it: a scope the kernel killed whole is gone before a pass can read it, and its kill is
   then in its slice's memory.events alone. Throws where a directory cannot be listed, so a walk
   that does not complete is a failure, never an empty set."
  [cgroup-root]
  (into (sorted-map)
        (concat
         (when-let [ns (nido-slice cgroup-root)]
           (for [slice ["nido-jobs.slice" "nido-sessions.slice"]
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

(defn- pg-login
  "How `sample!` reads the cluster a :pg scope's owner names — home and id — under nido home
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

;; ── the live pass ────────────────────────────────────────────────────────────

(def ^:private tool-limits
  "How long one call of each tool `sample!` starts may run before it is killed and answers
   nothing: df on every :fast pass, jstat twice per JVM, psql once per cluster, du once per
   directory. A call that overruns costs that call's points alone — never the pass, never another
   unit's points — and, since a pass's calls run at once (`concurrently`), holds its pass up by at
   most its limit however many of them hang: a :fast pass, whose only tool is df, ends within 5 s
   of its reads, a :dirs pass within du's 300 s, so the downsample after a :fast pass and the
   store's hold deadline never wait on a hung tool."
  {"df" 5000 "jstat" 10000 "psql" 10000 "du" 300000})

(defn- run
  "A tool's stdout, or nil when it cannot start, outruns `limit-ms` — it and every process it
   started are then killed — or, unless `partial-ok?` and it wrote some, exits non-zero. `env` is
   laid over this process's environment; a nil value removes the key."
  [argv & [{:keys [env partial-ok? limit-ms]}]]
  (try
    (let [env (reduce-kv (fn [m k v] (if (nil? v) (dissoc m k) (assoc m k v)))
                         (into {} (System/getenv)) (or env {}))
          pr (p/process argv {:out :string :err :string :env env})
          r (deref pr (long (or limit-ms 10000)) ::overran)]
      (if (= ::overran r)
        (do (p/destroy-tree pr) nil)
        (when (or (zero? (:exit r)) (and partial-ok? (not (str/blank? (:out r)))))
          (:out r))))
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

(defn ^{:malli/schema [:=> [:cat [:enum :fast :jvm :pg :dirs] [:map [:db-user-by-home {:optional true} [:map-of :string :string]]
                                                              [:tool-limits-ms {:optional true} [:map-of :string :int]]]]
                       [:or [:map [:kind [:enum :fast :jvm :pg :dirs]] [:at :int] [:covered [:set :string]] [:points [:vector :Point]]]
                        [:map [:failed [:enum :fast :jvm :pg :dirs]] [:at :int] [:why :string]]]]}
  sample!
  "Read the live host for one kind of pass — :fast (host and units), :jvm, :pg or :dirs — as
   {:kind :at :covered :points}: for a :fast pass :covered is every nido unit its complete walk of
   the cgroup tree found; for another the units, clusters or directories it read. A pass it could
   not read answers {:failed kind :at :why}. A :pg pass reads each cluster nido placed — a :pg
   scope, its home and id read from the scope's name by `scope-owner` — logging in as the :db-user
   `:db-user-by-home` hands for that home (`pg-login`); it reads no session state. Every tool call
   runs under its tool's limit (`tool-limits`, overridden per tool by `:tool-limits-ms`) and one
   that overruns is killed and costs only the points that call would have read. `:proc-root`,
   `:cgroup-root` and `:home` default to the host's own."
  [pass {:keys [db-user-by-home proc-root cgroup-root home tool-limits-ms]
         :or {proc-root "/proc" cgroup-root "/sys/fs/cgroup"}}]
  (let [t (System/currentTimeMillis)
        home (or home (str (core/nido-home)))
        limits (merge tool-limits tool-limits-ms)
        call (fn [tool-name argv & [opts]] (run argv (assoc opts :limit-ms (limits tool-name))))]
    (try
      (case pass
        :fast
        (let [units (unit-census cgroup-root)
              df (or (call "df" [(or (tool "df") "df") "-Pk" home]) "")]
          {:kind :fast :at t :covered (set (keys units))
           :points (into (host-points proc-root cgroup-root df t) (unit-points units proc-root t))})

        :jvm
        (let [jstat (tool "jstat")
              jvms (->> (java-pids proc-root)
                        (keep (fn [pid]
                                (when-let [unit (cgroup-unit (some->> (read-text (str proc-root "/" pid "/cgroup"))
                                                                      (re-find #"(?m)^0::(.*)$") second))]
                                  [unit pid])))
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
              reads (->> (for [[unit _] (unit-census cgroup-root)
                               :let [{:keys [kind parts]} (proc/scope-owner unit)]
                               :when (and (= :pg kind) parts)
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
          {:failed :dirs :at t :why "no du on PATH"}))
      (catch Exception e
        {:failed pass :at t :why (str (.getSimpleName (class e)) ": " (ex-message e))}))))
