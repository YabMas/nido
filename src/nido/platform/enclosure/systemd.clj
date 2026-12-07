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

(def ^:private capabilities
  {:enforcement :kernel :measures #{:mem-peak :cpu :io} :membership :exact})

(def ^:private class-slice
  {:job "nido-jobs" :session "nido-sessions" :operator "nido-operator"})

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

(defn- systemd-run []
  (when (str/starts-with? (str/lower-case (System/getProperty "os.name")) "linux")
    (some (fn [d] (let [f (io/file d "systemd-run")] (when (.canExecute f) (str f))))
          (str/split (or (System/getenv "PATH") "") (re-pattern java.io.File/pathSeparator)))))

(defn- available?
  "Whether this host has systemd-run and a user manager to ask: the user bus socket is there."
  []
  (boolean (and (systemd-run)
                (let [uid (some->> (try (slurp "/proc/self/status") (catch Exception _ nil))
                                   (re-find #"(?m)^Uid:\s+(\d+)") second)
                      rt  (or (System/getenv "XDG_RUNTIME_DIR") (when uid (str "/run/user/" uid)))]
                  (and rt (.exists (io/file rt "bus")))))))

(defn- rank-script
  "The shell that becomes the placed command: it sets its own oom_score_adj — which the command it
   execs keeps — then execs its arguments verbatim. A rank the kernel refuses still runs it."
  [class]
  (str (when-let [r (ranks class)] (str "echo " r " > /proc/self/oom_score_adj 2>/dev/null; "))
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
                  ["--" "sh" "-c" (rank-script class) "sh"]
                  argv))
     :env {}}))

(defn- answered
  "`res`, a bounded call's CallResult, as its output when it exited 0, else a reason it did not."
  [what res]
  (cond
    (:timed-out res) {:why (str what " did not answer within its deadline")}
    (:not-started res) {:why (str what " could not be started: " (:message res))}
    (zero? (:exit res)) {:out (:out res)}
    :else {:why (str what " exited " (:exit res) ": " (str/trim (str (:err res))))}))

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
  "Every pid in cgroup `cg` and the cgroups beneath it, read from cgroup.procs."
  [cg]
  (let [root (io/file (str "/sys/fs/cgroup" cg))]
    (->> (file-seq root)
         (filter #(= "cgroup.procs" (.getName ^java.io.File %)))
         (mapcat #(try (str/split-lines (slurp %)) (catch Exception _ [])))
         (keep parse-long)
         distinct sort vec)))

(defn- members [call id]
  (let [{:keys [cgroup why]} (cgroup call id)]
    (cond
      why {:unavailable true :why why}
      (nil? cgroup) {:members []}
      (not (.isDirectory (io/file (str "/sys/fs/cgroup" cgroup)))) {:members []}
      :else {:members (cgroup-pids cgroup)})))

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

(defn- adopt!
  "Move the live `pids` into a new scope inside the Enclosure's slice, through the user manager's
   StartTransientUnit (busctl, run through `call`), then give each moved one the class's rank."
  [call {:keys [id class]} pids]
  (let [unit (str "nido-adopted-" (nonce) ".scope")
        live (filterv alive? pids)
        gone (mapv (fn [p] {:pid p :why "not running"}) (remove (set live) pids))]
    (if (empty? live)
      {:adopted [] :failed gone}
      (let [r (answered "busctl StartTransientUnit"
                        (call (into ["busctl" "--user" "call" "org.freedesktop.systemd1"
                                     "/org/freedesktop/systemd1" "org.freedesktop.systemd1.Manager"
                                     "StartTransientUnit" "ssa(sv)a(sa(sv))" unit "fail" "5"]
                                    (map str (concat ["PIDs" "au" (count live)] live
                                                     ["Slice" "s" id "OOMPolicy" "s" "continue"
                                                      "CollectMode" "s" "inactive-or-failed"
                                                      "IOAccounting" "b" "true" 0])))
                              {:timeout-ms call-ms}))]
        (if-let [why (:why r)]
          {:adopted [] :failed (into gone (map (fn [p] {:pid p :why why})) live)}
          (let [in-scope? (fn [p] (try (str/includes? (slurp (str "/proc/" p "/cgroup")) (str "/" unit))
                                       (catch Exception _ false)))]
            (loop [n 0] (when (and (< n 20) (not (every? in-scope? live))) (Thread/sleep 50) (recur (inc n))))
            (let [{moved true missed false} (group-by (comp boolean in-scope?) live)
                  rank (ranks class)
                  {ranked true unranked false}
                  (group-by (fn [p] (or (nil? rank)
                                        (try (spit (str "/proc/" p "/oom_score_adj") (str rank)) true
                                             (catch Exception _ false))))
                            moved)]
              {:adopted (vec ranked)
               :failed  (-> gone
                            (into (map (fn [p] {:pid p :why "the manager did not move it"})) missed)
                            (into (map (fn [p] {:pid p :why (str "moved, but its oom_score_adj " rank " was refused")}))
                                  unranked))})))))))

(def driver
  "The operations of this driver, as the Enclosure port dispatches to them."
  {:owns?        #(boolean (re-matches id-pattern (str %)))
   :available?   available?
   :capabilities capabilities
   :new-id       new-id
   :owner-of     owner-of
   :default-caps default-caps
   :wrap         wrap
   :adopt!       adopt!
   :members      members
   :end!         end!
   :sample       sample
   :live         live})
