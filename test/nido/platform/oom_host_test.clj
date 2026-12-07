(ns nido.platform.oom-host-test
  "Host tests for the kernel and systemd behaviour the core-oom-protection design (ws-20261127-d6c06a,
   design seq 68) accepted unchecked until the build: they run the real kernel and the real user
   manager, at tiny caps so they stay cheap, and skip where no user manager places jobs.

     1. core-outlives-a-childs-oom    — a unit with the core's rendered OOM lines outlives a
                                        child's kernel OOM kill: active, same MainPID
     2. a-capped-job-dies-alone       — a job past its cap is killed whole, and a core stand-in, a
                                        session stand-in and the live nido-core.service are not
     3. fukan-runs-as-a-capped-job    — a fukan verb runs in a capped :job Enclosure, and one the
                                        cap kills reads :undecidable
     4. a-capped-jvm-sizes-to-its-cap — a JVM in a job sizes its heap to 3/4 of the cap; -Xmx wins
     5. ranks-order-the-host-oom      — 100 for the core's unit, 200 for a session, 900 for a job
                                        and for a job's child, read from /proc/<pid>/oom_score_adj

   Every placement is the Enclosure port's (the factory design, ws-20261205-0d3cbd): each test asks
   the systemd driver for an Enclosure of the class it means and runs the argv the driver wraps
   [host-protections-kept]. Every unit and scope a test starts is transient and collected, and
   none touches nido-core.service: the live core is only read."
  (:require
   [babashka.fs :as fs]
   [babashka.process :as bp]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]
   [nido.coordinator.daemon.systemd :as sd]
   [nido.design.check :as design]
   [nido.core.release :as release]
   [nido.platform.enclosure :as enclosure]
   [nido.platform.launch]
   [nido.platform.process :as proc]
   [tasks.nido-core :as nido-core]))

;; ── the host ─────────────────────────────────────────────────────────────────

(def ^:private systemd-run
  ;; The systemd driver encloses here only where its probe ran (`no-manager-no-scope`).
  (delay (when (= :systemd (:driver (enclosure/make {:kind :operator :id "oom-test"} :job {})))
           (some-> (fs/which "systemd-run") str))))

(defmacro ^:private on-a-placing-host
  "Run `body` where a user manager places jobs; say so and skip where none does."
  [& body]
  `(if @systemd-run
     (do ~@body)
     (println "skipped: no user systemd manager places jobs on this host")))

(defn- placed
  "`argv` as the systemd driver starts it in a new Enclosure of `class` with `caps` over the
   class's own."
  [class caps argv]
  (:argv (enclosure/wrap (enclosure/make {:kind :operator :id "oom-test"} class {:caps caps}) argv)))

(def ^:private mib (* 1024 1024))

(defn- await-until [f ms]
  (let [end (+ (System/currentTimeMillis) ms)]
    (loop [] (or (f) (when (< (System/currentTimeMillis) end) (Thread/sleep 50) (recur))))))

(defn- systemctl [& args]
  (str/trim (:out (bp/sh (into ["systemctl" "--user"] args)))))

(defn- unit-prop [unit prop] (systemctl "show" unit "-p" prop "--value"))

(def ^:private alloc
  "A process that asks for far more than any cap here and holds it: the kernel kills it, or the
   test sees it print."
  ["python3" "-c" "import time; x = bytearray(400*1024*1024); print('survived', flush=True); time.sleep(30)"])

(defn- rendered-oom-lines
  "The memory and kill lines the unit `spec` renders, as `-p` properties: the unit as nido
   installs it, not a copy of its settings."
  [spec]
  (vec (mapcat (fn [l] ["-p" l])
               (filter #(re-find #"^(OOMPolicy|OOMScoreAdjust|MemoryLow|KillMode)=" %)
                       (str/split-lines (sd/render-unit spec))))))

(defn- core-spec [] (nido-core/service-spec "/nonexistent/nido"))

(defn- start-service!
  "Start a transient user service `unit` carrying `props`, running `argv`; answer its MainPID."
  [unit props argv]
  (bp/sh (concat [@systemd-run "--user" "--quiet" "--collect" (str "--unit=" unit)] props ["--"] argv))
  (await-until #(let [p (parse-long (unit-prop unit "MainPID"))] (when (and p (pos? p)) p)) 5000))

(defn- stop-service! [unit] (bp/sh ["systemctl" "--user" "stop" unit]))

(defn- unit-name [kind] (str "nido-oomtest-" kind "-" (subs (str/replace (str (random-uuid)) "-" "") 0 12) ".service"))

(defn- oom-kills
  "How many processes the kernel's memory-cgroup OOM killed in `unit`'s cgroup."
  [unit]
  (or (some->> (proc/unit-cgroup unit)
               (#(str "/sys/fs/cgroup" % "/memory.events"))
               (#(try (slurp %) (catch Exception _ nil)))
               (re-find #"(?m)^oom_kill (\d+)") second parse-long)
      0))

(defn- bb-spec
  "The intake host's or the dashboard's spec, rendered against a throwaway release that carries a
   bb.edn — the spec refuses a release without one."
  [k]
  (let [root (str (fs/create-temp-dir {:prefix "spec-"}))
        cur  (str root "/current")]
    (try
      (fs/create-dirs cur)
      (spit (str cur "/bb.edn") "{}")
      (with-redefs [release/paths (constantly {:current cur :core root})]
        (nido-core/bb-service-spec k))
      (finally (fs/delete-tree root)))))

;; ── 1. core-outlives-a-childs-oom ────────────────────────────────────────────

(deftest a-unit-with-the-cores-oom-lines-outlives-a-childs-oom-kill
  (on-a-placing-host
   (doseq [[what spec] [["core" (core-spec)]
                        ["intake" (bb-spec :intake)]
                        ["dashboard" (bb-spec :dashboard)]]]
     (testing what
       (let [unit (unit-name what)
             ;; A cap on this test unit alone, so the child's allocation is killed inside it.
             props (into (rendered-oom-lines spec) ["-p" "MemoryMax=64M" "-p" "MemorySwapMax=0"])
             main (start-service! unit props ["sh" "-c" (str (str/join " " (map proc/quoted alloc)) " & exec sleep 30")])]
         (try
           (is (pos-int? main))
           (is (await-until #(pos? (oom-kills unit)) 10000) "the kernel OOM-killed the child")
           (Thread/sleep 500)
           (is (= "active" (unit-prop unit "ActiveState")) "the unit is still active")
           (is (= (str main) (unit-prop unit "MainPID")) "with the same MainPID")
           (is (= "0" (unit-prop unit "NRestarts")))
           (finally (stop-service! unit))))))))

(deftest without-the-rendered-policy-a-childs-oom-kill-stops-the-unit
  ;; The control: systemd's default OOMPolicy=stop is what took the core down on 2026-11-27.
  (on-a-placing-host
   (let [unit (unit-name "control")
         main (start-service! unit ["-p" "MemoryMax=64M" "-p" "MemorySwapMax=0"]
                              ["sh" "-c" (str (str/join " " (map proc/quoted alloc)) " & exec sleep 30")])]
     (try
       (is (pos-int? main))
       (is (await-until #(not= "active" (unit-prop unit "ActiveState")) 10000)
           "under the default policy the unit is stopped")
       (finally (stop-service! unit))))))

;; ── 2. a-capped-job-dies-alone ───────────────────────────────────────────────

(deftest a-job-past-its-cap-dies-whole-and-alone
  (on-a-placing-host
   (let [core-unit (unit-name "core")
         core-main (start-service! core-unit (rendered-oom-lines (core-spec)) ["sleep" "60"])
         session (bp/process (placed :session {} ["sleep" "60"]))
         live-core (let [p (unit-prop "nido-core.service" "MainPID")] (when (not= "0" p) p))
         dir (fs/create-temp-dir)
         child-f (str (fs/path dir "child"))
         job (bp/sh (placed :job {:memory (* 64 mib)}
                            ["sh" "-c" (str "sleep 60 & echo $! > " child-f "; "
                                            (str/join " " (map proc/quoted alloc)))]))]
     (try
       (is (not (str/includes? (:out job) "survived")) "the job never held what it asked for")
       (is (= 137 (:exit job)) "it was killed, as any dying run reads")
       (let [child (parse-long (str/trim (slurp child-f)))]
         (is (await-until #(not (proc/process-alive? child)) 5000)
             "OOMPolicy=kill ended every process of its scope, not only the one over the cap"))
       (is (= "active" (unit-prop core-unit "ActiveState")) "the core stand-in keeps running")
       (is (= (str core-main) (unit-prop core-unit "MainPID")))
       (is (.isAlive ^Process (:proc session)) "the session stand-in keeps running")
       (when live-core
         (is (= live-core (unit-prop "nido-core.service" "MainPID")) "and so does this host's own core"))
       (finally (stop-service! core-unit) (bp/destroy session) (fs/delete-tree dir))))))

;; ── 3. fukan-runs-as-a-capped-job ────────────────────────────────────────────

(deftest a-fukan-verb-runs-in-a-capped-job-scope
  (on-a-placing-host
   (let [wt (fs/create-temp-dir)
         probe ["sh" "-c" (str "cg=$(sed -n 's/^0:://p' /proc/self/cgroup); echo $cg; "
                               "cat /sys/fs/cgroup$cg/memory.max /sys/fs/cgroup$cg/memory.swap.max /proc/self/oom_score_adj; "
                               "echo \"$JAVA_TOOL_OPTIONS\"")]]
     (try
       (let [{:keys [out]} (#'design/run-fukan {:cmd probe} wt "check" [] 30000)
             [cg mem swap rank jto] (str/split-lines out)]
         (is (and (re-find #"/nido\.slice/nido-jobs\.slice/nido-jobs-[^/]+\.slice/[^/]+$" cg)
                  (= :job (:class (enclosure/owner-of (second (re-find #"/(nido-jobs-[^/]+\.slice)/" cg))))))
             "a :job Enclosure of its own in the jobs' slice")
         (is (= (str (* 8 1024 1024 1024)) mem) "capped at 8G")
         (is (= "0" swap) "with no swap")
         (is (= "900" rank))
         (is (str/includes? jto "-XX:MaxRAMPercentage=75")))
       (finally (fs/delete-tree wt))))))

(deftest a-fukan-verb-the-cap-kills-is-undecidable
  (on-a-placing-host
   (let [wt (fs/create-temp-dir)]
     (try
       (fs/create-dirs (fs/path wt "canvas"))
       (spit (str (fs/path wt "canvas" "bands.clj")) "(ns canvas.bands)")
       (with-redefs [design/fukan-caps {:memory (* 64 mib)}
                     nido.platform.project/get-project (constantly {:design {:cmd alloc}})]
         (let [r (design/check "p" (str wt))]
           (is (= :undecidable (:status r)) "the kill reads as a check that did not complete")))
       (finally (fs/delete-tree wt))))))

;; ── 4. a-capped-jvm-sizes-to-its-cap ─────────────────────────────────────────

(defn- max-heap [extra]
  (some->> (bp/sh (placed :job {:memory (* 256 mib)}
                         (concat ["java"] extra ["-XX:+PrintFlagsFinal" "-version"])))
           :out (re-find #"MaxHeapSize\s+=\s+(\d+)") second parse-long))

(deftest a-jvm-in-a-job-sizes-its-heap-to-three-quarters-of-the-cap
  (on-a-placing-host
   (if-not (fs/which "java")
     (println "skipped: no java on PATH")
     (do
       (is (= (* 192 1024 1024) (max-heap [])) "3/4 of a 256M cap, not the JVM's default quarter")
       (is (= (* 64 1024 1024) (max-heap ["-Xmx64m"])) "an explicit -Xmx wins")))))

;; ── 5. ranks-order-the-host-oom ──────────────────────────────────────────────

(defn- ranks-of
  "What an Enclosure of `class` gives a process, and that process's child and grandchild."
  [class]
  (str/split-lines
   (:out (bp/sh (placed class (if (= :job class) {:memory (* 64 mib)} {})
                        ["sh" "-c" "cat /proc/self/oom_score_adj; sh -c 'cat /proc/self/oom_score_adj; sh -c \"cat /proc/self/oom_score_adj\"'"])))))

(deftest the-three-ranks-read-from-proc
  (on-a-placing-host
   (is (= ["900" "900" "900"] (ranks-of :job)) "a job, and every descendant that sets none")
   (is (= ["200" "200" "200"] (ranks-of :session)) "a session's service")
   (let [unit (unit-name "rank")
         main (start-service! unit (rendered-oom-lines (core-spec)) ["sleep" "30"])]
     (try
       (is (= "100" (str/trim (slurp (str "/proc/" main "/oom_score_adj")))) "the core's unit, as rendered")
       (finally (stop-service! unit))))))
