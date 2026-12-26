(ns nido.platform.enclosure.systemd
  "The Linux Enclosure driver: kernel-enforced caps, exact membership, cgroup-read usage.

   An Enclosure is a transient user slice of its own — nido-jobs-<stem>.slice for a :job one,
   nido-sessions-<stem>.slice for a :session one, nido-operator-<stem>.slice for an :operator one —
   so systemd nests it under nido-jobs.slice, nido-sessions.slice or nido-operator.slice by its
   name alone, and every process started in it is a transient scope of its own inside it. The
   slice's id is the unit name its usage is recorded under; its cgroup holds every member.

   Placement follows the class alone, never the Owner: a :job process's scope is capped (the
   Enclosure's :memory, no swap, OOMPolicy=kill, its :tasks) at oom_score_adj 900; a :session
   one is uncapped, OOMPolicy=continue, at 200; an :operator one is uncapped and given no rank. A
   live process is adopted by moving it into a new scope in the slice, through the user manager.

   HIDES systemd-run (an argv `wrap` builds), slice and scope naming, OOM ranks and cgroup file
   reading. Every command it makes — systemctl, busctl — runs through the bounded call its caller
   hands it; it starts nothing itself. Its one public var is `driver`, the operations the port
   dispatches to."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]))

(defn- read-proc
  "A /proc file's contents, or nil where it cannot be read. Read as bytes, never with slurp: a
   /proc file reports size 0, and the buffered stream slurp opens on it throws \"Invalid argument\"
   under babashka (JDK 25's FileInputStream.available on Linux 7)."
  [path]
  (try (String. (java.nio.file.Files/readAllBytes (java.nio.file.Paths/get (str path) (make-array String 0))) "UTF-8")
       (catch Exception _ nil)))

(def ^:private capabilities
  {:enforcement :kernel :measures #{:mem-peak :cpu :io} :membership :exact})

(def ^:private class-slice
  {:job "nido-jobs" :session "nido-sessions" :operator "nido-operator"})

(def class-slices
  "The slices this driver nests every Enclosure under, one per class, each holding every Enclosure
   of its class."
  (into #{} (map #(str % ".slice")) (vals class-slice)))

(def ^:private ranks
  "The oom_score_adj a process placed in each class sets for itself, inherited by what it starts.
   An :operator process keeps the rank it was started with: its services' units set theirs."
  {:job 900 :session 200})

(def ^:private id-pattern
  #"nido-(?:jobs|sessions|operator)-[A-Za-z0-9_.:\\]+_[0-9a-f]{16}\.slice")

(def ^:private call-ms 15000)

(defn- escape
  "`s` with every UTF-8 byte outside [A-Za-z0-9_.:] written \\xNN — systemd's own escape, so a
   dash, which would nest the slice, never appears in a part."
  [s]
  (let [sb (StringBuilder.)]
    (doseq [b (.getBytes (str s) java.nio.charset.StandardCharsets/UTF_8)]
      (let [c (bit-and (int b) 0xff)]
        (if (or (<= 48 c 57) (<= 65 c 90) (<= 97 c 122) (#{95 46 58} c))
          (.append sb (char c))
          (.append sb (format "\\x%02x" c)))))
    (str sb)))

(defn- unescape
  "`s` with every \\xNN `escape` wrote read back as its byte."
  [s]
  (let [bs (java.io.ByteArrayOutputStream.)]
    (loop [i 0]
      (when (< i (count s))
        (if (and (= \\ (.charAt ^String s i)) (< (+ i 3) (count s)) (= \x (.charAt ^String s (inc i))))
          (do (.write bs (Integer/parseInt (subs s (+ i 2) (+ i 4)) 16)) (recur (+ i 4)))
          (do (.write bs (int (.charAt ^String s i))) (recur (inc i))))))
    (String. (.toByteArray bs) java.nio.charset.StandardCharsets/UTF_8)))

(defn- owner-of
  "The class and Owner an Enclosure id names, read back from its slice name: {:class :owner
   {:kind :id}}, :truncated true where the owner's label was cut to fit, else nil."
  [id]
  (when-let [[_ slice label] (re-matches #"nido-(jobs|sessions|operator)-(.+)_[0-9a-f]{16}\.slice" (str id))]
    (let [text (unescape label)
          [kind oid] (str/split text #":" 2)]
      (when (and (seq kind) oid)
        (cond-> {:class ({"jobs" :job "sessions" :session "operator" :operator} slice)
                 :owner {:kind (keyword kind) :id oid}}
          (>= (count label) 120) (assoc :truncated true))))))

(defn- nonce []
  (subs (str/replace (str (java.util.UUID/randomUUID)) "-" "") 0 16))

(defn- new-id
  "A slice name of its own for an Enclosure of `class` owned by `owner`: its owner's kind and id
   (escaped, at most 120 characters of them) for a person reading systemctl, and a nonce."
  [{:keys [kind id]} class]
  (let [label (escape (str (name kind) ":" id))]
    (str (class-slice class) "-" (subs label 0 (min 120 (count label))) "_" (nonce) ".slice")))

(defn- default-caps [class]
  (if (= :job class) {:memory (* 12 1024 1024 1024) :tasks 8000} {}))

(defn- linux? []
  (str/starts-with? (str/lower-case (System/getProperty "os.name")) "linux"))

(defn- systemd-run []
  (when (linux?)
    (some (fn [d] (let [f (io/file d "systemd-run")] (when (.canExecute f) (str f))))
          (str/split (or (System/getenv "PATH") "") (re-pattern java.io.File/pathSeparator)))))

(defn- available?
  "Whether this host has systemd-run and a user manager to ask: the user bus socket is there."
  []
  (boolean (and (systemd-run)
                (let [uid (some->> (read-proc "/proc/self/status")
                                   (re-find #"(?m)^Uid:\s+(\d+)") second)
                      rt  (or (System/getenv "XDG_RUNTIME_DIR") (when uid (str "/run/user/" uid)))]
                  (and rt (.exists (io/file rt "bus")))))))

(def ^:private jobs-slice-limits
  "What every :job Enclosure together may hold: the ceiling on nido-jobs.slice, under which each
   one's slice nests by its name. 48G is the host's 89 GB less the core (~6 GB), the sessions
   (~25-30 GB) and about 8 GB for the desktop and kernel; past MemoryHigh the kernel throttles
   jobs, at MemoryMax its memory-cgroup OOM picks one among them."
  [["MemoryHigh" "40G"] ["MemoryMax" "48G"] ["MemorySwapMax" "0"]])

(defn- job-heap-option
  "The JVM option every process a :job Enclosure with `caps` starts runs with, appended to any
   JAVA_TOOL_OPTIONS it already has; an explicit -Xmx still wins. A caller that names its own
   memory cap sizes it for the one command it starts, whose JVM takes three quarters of it. Under
   the class's default cap runs a whole Job — an agent and every check and test suite it starts —
   and each JVM grows its heap toward its limit whether or not it needs to, so there a JVM takes
   30%, which lets two run beside the agent: any more, and what one leaves uncollected ends the
   whole Job. Only this driver sets it: only here does the JVM see the cap."
  [caps]
  (str "-XX:MaxRAMPercentage="
       (if (= (:memory caps) (:memory (default-caps :job))) 30 75)))

(def ^:private pre-job-heap-var
  "Where a :job process keeps the JAVA_TOOL_OPTIONS it was started with, for a :session process
   started beneath it to restore: \"x\" before the value when it had one, empty when it had none.
   Set by the outermost :job process only, so a job beneath a job keeps what preceded them both."
  "NIDO_PRE_JOB_JAVA_TOOL_OPTIONS")

(defn- rank-script
  "The shell that becomes the placed command: it sets its own oom_score_adj — which the command it
   execs keeps — and its JVM options, then execs its arguments verbatim. A :job one appends its
   `caps`' heap option where they cap its memory; a :session one started beneath a job puts back what
   preceded the job's, so the option sizes only JVMs a job's cap bounds. A rank the kernel refuses
   still runs it."
  [class caps]
  (str (when-let [r (ranks class)] (str "echo " r " > /proc/self/oom_score_adj 2>/dev/null; "))
       (case class
         :job     (when (:memory caps)
                    (str "if [ -z \"${" pre-job-heap-var "+x}\" ]; then "
                         pre-job-heap-var "=\"${JAVA_TOOL_OPTIONS+x}${JAVA_TOOL_OPTIONS-}\"; "
                         "export " pre-job-heap-var "; fi; "
                         "JAVA_TOOL_OPTIONS=\"${JAVA_TOOL_OPTIONS:+$JAVA_TOOL_OPTIONS }" (job-heap-option caps) "\"; "
                         "export JAVA_TOOL_OPTIONS; "))
         :session (str "if [ -n \"${" pre-job-heap-var "+x}\" ]; then "
                       "if [ -n \"$" pre-job-heap-var "\" ]; then "
                       "JAVA_TOOL_OPTIONS=\"${" pre-job-heap-var "#x}\"; export JAVA_TOOL_OPTIONS; "
                       "else unset JAVA_TOOL_OPTIONS; fi; "
                       "unset " pre-job-heap-var "; fi; ")
         nil)
       "exec \"$@\""))

(defn- wrap
  [{:keys [id class caps]} argv]
  (let [unit (str "nido-in-" (nonce) ".scope")]
    {:argv (into [(or (systemd-run) "systemd-run") "--user" "--scope" "--quiet" "--collect"
                  "--expand-environment=no" (str "--unit=" unit) (str "--slice=" id)
                  "-p" "IOAccounting=yes"]
                 (concat
                  (case class
                    :job (concat ["-p" "MemorySwapMax=0" "-p" "OOMPolicy=kill"]
                                 (when-let [m (:memory caps)] ["-p" (str "MemoryMax=" m)])
                                 (when-let [t (:tasks caps)] ["-p" (str "TasksMax=" t)]))
                    :session ["-p" "OOMPolicy=continue"]
                    :operator ["-p" "OOMPolicy=continue"])
                  ["--" "sh" "-c" (rank-script class caps) "sh"]
                  argv))
     ;; systemd-run --user finds the user manager through these, so a start whose environment
     ;; is cleared still reaches it.
     :env (into {} (keep (fn [k] (some->> (System/getenv k) (vector k))))
                ["XDG_RUNTIME_DIR" "DBUS_SESSION_BUS_ADDRESS"])}))

(defn- answered
  "`res`, a bounded call's CallResult, as its output when it exited 0, else a reason it did not."
  [what res]
  (cond
    (:timed-out res) {:why (str what " did not answer within its deadline")}
    (:not-started res) {:why (str what " could not be started: " (:message res))}
    (zero? (:exit res)) {:out (:out res)}
    :else {:why (str what " exited " (:exit res) ": " (str/trim (str (:err res))))}))

(defn- probe!
  "Whether this driver encloses on this host, decided once by its launcher: nido-jobs.slice takes
   its ceiling (`jobs-slice-limits`) and a :job scope carrying every property a :job Enclosure's
   scope is placed with starts `true` and exits 0 within 10s, each command run through `call`. A
   systemd-run on PATH proves no manager answers, and a systemd too old for a property would refuse
   every job, so the probe is a placement. Answers {:encloses true} or {:why …}."
  [call]
  (if-not (available?)
    {:why "no systemd-run on PATH, or no user manager's bus"}
    (let [ceiling (answered "systemctl set-property"
                            (call (into ["systemctl" "--user" "set-property" "--runtime" "nido-jobs.slice"]
                                        (map (fn [[k v]] (str k "=" v)) jobs-slice-limits))
                                  {:timeout-ms call-ms}))]
      (if-let [why (:why ceiling)]
        {:why why}
        (let [r (answered "the probe scope"
                          (call [(systemd-run) "--user" "--scope" "--quiet" "--collect"
                                 "--slice=nido-jobs.slice" "-p" "IOAccounting=yes"
                                 "-p" "MemorySwapMax=0" "-p" "OOMPolicy=kill" "-p" "MemoryMax=1G"
                                 "-p" "TasksMax=8000" "--" "true"]
                                {:timeout-ms 10000}))]
          (if-let [why (:why r)] {:why why} {:encloses true}))))))

(defn- cgroup
  "The slice's cgroup path as the user manager names it: {:cgroup path}, {:cgroup nil} for a slice
   that is not active (no member), or {:why …} when systemctl did not answer."
  [call id]
  (let [r (answered "systemctl show" (call ["systemctl" "--user" "show" "-p" "ControlGroup" "--value" id]
                                           {:timeout-ms call-ms}))]
    (if-let [out (:out r)]
      {:cgroup (not-empty (str/trim out))}
      r)))

(defn- cgroup-pids
  "Every pid in cgroup `cg` and the cgroups beneath it, read from cgroup.procs; nil where one of
   them cannot be read — a population not read is never one of no process."
  [cg]
  (let [root (io/file (str "/sys/fs/cgroup" cg))]
    (try
      (->> (file-seq root)
           (filter #(= "cgroup.procs" (.getName ^java.io.File %)))
           (mapcat #(str/split-lines (slurp %)))
           (keep parse-long)
           distinct sort vec)
      (catch Exception _ nil))))

(defn- members [call id]
  (let [{:keys [cgroup why]} (cgroup call id)]
    (cond
      why {:unavailable true :why why}
      (nil? cgroup) {:members []}
      (not (.isDirectory (io/file (str "/sys/fs/cgroup" cgroup)))) {:members []}
      :else (if-let [pids (cgroup-pids cgroup)]
              {:members pids}
              {:unavailable true :why (str "the population of " cgroup " could not be read")}))))

(defn- elsewhere
  "Which of `pids` run in the slice of another Enclosure than `home`, each read from its own
   /proc/<pid>/cgroup, so no command runs. One that has ended is in none. `home` is an id, or a
   process whose own slice is meant: what it starts runs in that one, whatever its marker says."
  [_call home pids]
  (let [starter (:pid home)
        slice   (fn [p]
                  (if-let [text (read-proc (str "/proc/" p "/cgroup"))]
                    (or (re-find id-pattern text) :none)
                    (when-not (.exists (io/file (str "/proc/" p))) :none)))
        read    (mapv (juxt identity slice) (cond->> pids starter (cons starter)))]
    (if-let [[p] (first (filter (comp nil? second) read))]
      {:unavailable true :why (str "the cgroup of process " p " could not be read")}
      (let [own (if starter (second (first read)) home)]
        {:elsewhere (into [] (comp (remove (comp (hash-set :none own) second)) (map first))
                          (cond-> read starter rest))}))))

;; `adopt-live!` alone makes scopes of this name, so a process in one was moved there, or descends
;; from one that was.
(def ^:private adopted-prefix "nido-adopted-")

(defn- moved-in?
  "Whether process `pid` runs in a scope of an Enclosure's slice that live processes were moved into
   (`adopt-live!`), so the marker in its environment may be older than its place. True too where it
   lives and its cgroup cannot be read: `elsewhere` then answers that, rather than a marker trusted
   unread. False on a host with no /proc."
  [pid]
  (if-let [text (read-proc (str "/proc/" pid "/cgroup"))]
    (boolean (and (re-find id-pattern text) (str/includes? text (str "/" adopted-prefix))))
    (.exists (io/file (str "/proc/" pid)))))

(defn- end! [call id]
  (let [stop (answered "systemctl stop" (call ["systemctl" "--user" "stop" id] {:timeout-ms 60000}))]
    (if-let [why (:why stop)]
      {:ended false :why why}
      (let [m (members call id)]
        (cond
          (:unavailable m) {:ended false :why (:why m)}
          (empty? (:members m)) {:ended true}
          :else {:ended false :why (str "members still live after stopping " id ": " (pr-str (:members m)))})))))

(defn- read-num [f]
  (try (some-> (slurp f) str/trim parse-long) (catch Exception _ nil)))

(defn- sample [call id]
  (let [{:keys [cgroup why]} (cgroup call id)]
    (cond
      why {:unavailable true :why why}
      (nil? cgroup) {:usage {}}
      :else
      (let [dir   (str "/sys/fs/cgroup" cgroup)
            peak  (read-num (io/file dir "memory.peak"))
            cur   (read-num (io/file dir "memory.current"))
            cpu   (some->> (try (slurp (io/file dir "cpu.stat")) (catch Exception _ nil))
                           (re-find #"(?m)^usage_usec (\d+)") second parse-long)
            io-st (try (slurp (io/file dir "io.stat")) (catch Exception _ nil))
            sum   (fn [k] (when io-st (reduce + 0 (map (comp parse-long second) (re-seq (re-pattern (str k "=(\\d+)")) io-st)))))]
        {:usage {:mem-peak  {:value (or peak cur) :partial (nil? peak)}
                 :mem-bytes {:value cur :partial false}
                 :cpu-usec  {:value cpu :partial false}
                 :io-rbytes {:value (sum "rbytes") :partial (nil? io-st)}
                 :io-wbytes {:value (sum "wbytes") :partial (nil? io-st)}}}))))

(defn- live [call]
  (let [r (answered "systemctl list-units"
                    (call ["systemctl" "--user" "list-units" "--type=slice" "--state=active"
                           "--plain" "--no-legend" "nido-*"]
                          {:timeout-ms call-ms}))]
    (if-let [why (:why r)]
      {:unavailable true :why why}
      {:live (into #{} (keep #(re-find id-pattern %)) (str/split-lines (:out r)))})))

(defn- alive? [pid]
  (boolean (some-> (java.lang.ProcessHandle/of pid) (.orElse nil) .isAlive)))

(defn- cap-properties
  "The unit properties that hold a slice to an Enclosure's `caps` — its memory cap with no swap, and
   its task cap — as `systemctl set-property` takes them, or nil for an Enclosure its class leaves
   uncapped."
  [caps]
  (when (or (:memory caps) (:tasks caps))
    (cond-> ["MemorySwapMax=0"]
      (:memory caps) (conj (str "MemoryMax=" (:memory caps)))
      (:tasks caps)  (conj (str "TasksMax=" (:tasks caps))))))

(defn- ^{:malli/schema [:=> [:cat fn? :Enclosure [:sequential :int]]
                         [:map [:adopted [:vector :int]] [:failed [:vector [:map [:pid :int] [:why :string]]]]]]}
  adopt-live!
  "Move the live `pids` into a new scope inside the Enclosure's slice, through the user manager's
   StartTransientUnit (busctl, run through `call`), hold that slice — the moved processes and every
   one later placed in the Enclosure beside them — to the Enclosure's caps, then give each moved
   one the class's rank. A process moved into a slice its caps could not be set on is answered
   failed, with why: it runs in the Enclosure, uncapped."
  [call {:keys [id class caps]} pids]
  (let [unit (str adopted-prefix (nonce) ".scope")
        live (filterv alive? pids)
        gone (mapv (fn [p] {:pid p :why "not running"}) (remove (set live) pids))]
    (if (empty? live)
      {:adopted [] :failed gone}
      (let [r (answered "busctl StartTransientUnit"
                        (call (into ["busctl" "--user" "call" "org.freedesktop.systemd1"
                                     "/org/freedesktop/systemd1" "org.freedesktop.systemd1.Manager"
                                     "StartTransientUnit" "ssa(sv)a(sa(sv))" unit "fail" "5"]
                                    (map str (concat ["PIDs" "au" (count live)] live
                                                     ["Slice" "s" id "OOMPolicy" "s" (if (= :job class) "kill" "continue")
                                                      "CollectMode" "s" "inactive-or-failed"
                                                      "IOAccounting" "b" "true" 0])))
                              {:timeout-ms call-ms}))]
        (if-let [why (:why r)]
          {:adopted [] :failed (into gone (map (fn [p] {:pid p :why why})) live)}
          (let [in-scope? (fn [p] (boolean (some-> (read-proc (str "/proc/" p "/cgroup"))
                                                         (str/includes? (str "/" unit)))))]
            (loop [n 0] (when (and (< n 20) (not (every? in-scope? live))) (Thread/sleep 50) (recur (inc n))))
            (let [{moved true missed false} (group-by (comp boolean in-scope?) live)
                  ;; Set once the scope runs in the slice: the slice is the Enclosure's cgroup, so
                  ;; its caps hold every process placed in it, moved here or started there later.
                  capped   (when-let [props (when (seq moved) (cap-properties caps))]
                             (answered "systemctl set-property"
                                       (call (into ["systemctl" "--user" "set-property" "--runtime" id] props)
                                             {:timeout-ms 30000})))
                  uncapped (:why capped)
                  moved    (if uncapped [] moved)
                  rank (ranks class)
                  {ranked true unranked false}
                  (group-by (fn [p] (or (nil? rank)
                                        (try (spit (str "/proc/" p "/oom_score_adj") (str rank)) true
                                             (catch Exception _ false))))
                            moved)]
              {:adopted (vec ranked)
               :failed  (-> gone
                            (into (map (fn [p] {:pid p :why "the manager did not move it"})) missed)
                            (into (map (fn [p] {:pid p :why (str "moved, but its Enclosure's caps were refused: " uncapped)}))
                                  (when uncapped (filter in-scope? live)))
                            (into (map (fn [p] {:pid p :why (str "moved, but its oom_score_adj " rank " was refused")}))
                                  unranked))})))))))

(def driver
  "The operations of this driver, as the Enclosure port dispatches to them."
  {:owns?        #(boolean (re-matches id-pattern (str %)))
   :available?   available?
   ;; Whether this driver may have enclosed on this host at some start: `available?` answers for now
   ;; alone, and what it made outlives the bus or the systemd-run it was made through.
   :may-have-enclosed? #(linux?)
   :probe!       probe!
   :capabilities capabilities
   :new-id       new-id
   :owner-of     owner-of
   :default-caps default-caps
   :wrap         wrap
   :adopt!       adopt-live!
   :members      members
   :elsewhere    elsewhere
   :moved-in?    moved-in?
   :end!         end!
   :sample       sample
   :live         live})
