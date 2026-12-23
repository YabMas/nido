(ns nido.platform.launch-test
  "The job-launch floor (the factory design, ws-20261205-0d3cbd): the launcher and the Enclosure
   port, run for real on the host's driver, and the systemd driver's argv read as a value."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [nido.platform.core :as core]
            [nido.platform.enclosure :as enclosure]
            [nido.platform.enclosure.systemd :as systemd]
            [nido.platform.launch :as launch]))

(def ^:private committed
  {:attempt (fn [_] {:recorded :committed :position 1 :committed-at (System/currentTimeMillis)})
   :owner   (fn [_] {:recorded :committed :position 1 :committed-at 0})})

(def ^:dynamic ^:private *root* nil)

(use-fixtures :each
  (fn [t]
    (let [root (str (fs/create-temp-dir {:prefix "launch"}))]
      (binding [*root* root]
        (with-redefs [core/nido-root (constantly root)]
          (try (t) (finally (fs/delete-tree root))))))))

(defn- job-enclosure [id] (enclosure/make {:kind :job :id id} :job {}))

(defn- await-members [id pred]
  (let [until (+ (System/currentTimeMillis) 10000)]
    (loop []
      (let [m (enclosure/members launch/call! id)]
        (if (or (pred m) (> (System/currentTimeMillis) until)) m (do (Thread/sleep 100) (recur)))))))

(deftest a-bounded-call-answers-its-exit-its-deadline-or-why-it-did-not-start
  (is (= {:exit 0 :out "hi\n" :err ""} (launch/call! ["echo" "hi"] {:timeout-ms 5000})))
  (is (= "x" (:out (launch/call! ["cat"] {:timeout-ms 5000 :in "x"}))))
  (is (= {:timed-out true} (launch/call! ["sleep" "30"] {:timeout-ms 200})))
  (is (:not-started (launch/call! ["nido-no-such-program"] {:timeout-ms 1000})))
  (testing "a call without a deadline does not start"
    (is (:not-started (launch/call! ["true"] {})))))

(deftest a-bounded-call-ends-its-descendants-at-its-deadline
  (let [marker (str *root* "/child-pid")]
    (is (= {:timed-out true}
           (launch/call! ["sh" "-c" (str "sleep 30 & echo $! > " marker "; wait")] {:timeout-ms 500})))
    (let [pid (parse-long (str/trim (slurp marker)))]
      (Thread/sleep 300)
      (is (not (some-> (java.lang.ProcessHandle/of pid) (.orElse nil) .isAlive))
          "the backgrounded child went with the call"))))

(deftest nothing-starts-unless-the-recorder-commits
  (testing "no recorder bound"
    (binding [launch/*recorder* nil]
      (is (= :unrecorded (:refused (launch/start-attempt! {:id "j" :attempt 1 :argv ["true"]} (job-enclosure "j")))))
      (is (= :unreachable (:refused (launch/start-owned! (job-enclosure "j") ["true"]
                                                         {:in :kept :out :kept :err :kept} :enclosure))))))
  (testing "the core refused"
    (binding [launch/*recorder* {:attempt (fn [_] {:recorded :refused :reason :owner-gone})
                                 :owner   (fn [_] {:recorded :refused :reason :owner-gone})}]
      (is (= :unrecorded (:refused (launch/start-attempt! {:id "j" :attempt 1 :argv ["true"]} (job-enclosure "j")))))
      (is (= :unowned (:refused (launch/start-owned! (job-enclosure "j") ["true"]
                                                     {:in :kept :out :kept :err :kept} :enclosure)))))))

(deftest an-attempt-ends-in-one-outcome-and-keeps-its-record
  (binding [launch/*recorder* committed]
    (let [s (launch/start-attempt! {:id "j1" :attempt 1
                                    :argv ["sh" "-c" "echo out; echo boom >&2; exit 3"]}
                                   (job-enclosure "j1"))]
      (is (:started s))
      (is (= {:ended :exited :exit 3} (launch/await-outcome! s)))
      (let [r (launch/kept-record "j1" 1)]
        (is (= "boom\n" (:stderr r)))
        (is (int? (:started-ms r)))
        (is (int? (:last-write-ms r)))
        (is (= [] (:unreadable r)))))))

(deftest only-an-old-finished-attempt-of-the-type-loses-its-output
  (let [now  (System/currentTimeMillis)
        day  (* 24 60 60 1000)
        keep! (fn [job age exit]
                (let [dir (io/file *root* "launch" "jobs" (java.net.URLEncoder/encode job "UTF-8") "attempt-1")
                      at  (- now age)]
                  (.mkdirs dir)
                  (doseq [[f s] (cond-> {"out" "report" "err" "why"} exit (assoc "exit" exit))]
                    (spit (io/file dir f) s)
                    (.setLastModified (io/file dir f) at))))
        old    "operator:clutch/fukan-check-0a1b2c3d"
        fresh  "nido/ws-1/fukan-check-0a1b2c3e"
        going  "nido/ws-1/fukan-check-0a1b2c3f"
        agent  "nido/ws-1/agent-run-0a1b2c3d"
        named  "nido/fukan-check-0a1b2c3d/agent-run-0a1b2c3d"
        out    #(:stdout (launch/kept-record % 1))]
    (is (= {:files 0 :bytes 0} (launch/expire-outputs! "fukan-check" day now)) "no job has run yet")
    (keep! old (* 2 day) "0")
    (keep! fresh 1000 "0")
    (keep! going (* 2 day) nil)
    (keep! agent (* 2 day) "0")
    (keep! named (* 2 day) "0")
    (is (= {:files 1 :bytes 6} (launch/expire-outputs! "fukan-check" day now)))
    (is (nil? (out old)))
    (is (= "why" (:stderr (launch/kept-record old 1))) "the rest of its record stays")
    (is (= {:exit 0} (launch/exit-of (str "attempt:1:" old))))
    (doseq [j [fresh going agent named]] (is (= "report" (out j)) j))
    (is (= {:files 0 :bytes 0} (launch/expire-outputs! "fukan-check" day now)) "and goes once")))

(deftest a-program-the-host-cannot-run-exits-127-with-why
  (binding [launch/*recorder* committed]
    (let [s (launch/start-attempt! {:id "j" :attempt 1 :argv ["nido-no-such-program"]} (job-enclosure "j"))]
      (is (= {:ended :exited :exit 127} (launch/await-outcome! s)))
      (is (str/includes? (:stderr (launch/kept-record "j" 1)) "nido-no-such-program")))))

(deftest a-clock-that-runs-out-ends-the-attempt-and-its-enclosure-empties
  (binding [launch/*recorder* committed]
    (let [enc (job-enclosure "j2")
          s   (launch/start-attempt! {:id "j2" :attempt 1 :argv ["sleep" "30"]
                                      :timeouts {:budget 60000 :start-to-close 1000}}
                                     enc)]
      (is (seq (:members (await-members (:id enc) #(seq (:members %))))) "the Attempt is a member")
      (is (= {:ended :clock :clock :start-to-close} (launch/await-outcome! s)))
      (is (= {:members []} (await-members (:id enc) #(empty? (:members %))))))))

(deftest a-heartbeat-ends-a-silent-attempt
  (binding [launch/*recorder* committed]
    (let [s (launch/start-attempt! {:id "j3" :attempt 1 :argv ["sleep" "30"]
                                    :timeouts {:budget 60000 :heartbeat 800}}
                                   (job-enclosure "j3"))]
      (is (= {:ended :clock :clock :heartbeat} (launch/await-outcome! s))))))

(deftest a-service-attempt-is-unawaited-and-its-exit-is-read-from-its-record
  (binding [launch/*recorder* committed]
    (let [enc (enclosure/make {:kind :session :id "s1"} :session {})
          s   (launch/start-service! {:id "svc" :attempt 1 :session "s1" :argv ["sleep" "30"]} enc)
          dir (str (io/file *root* "launch" "jobs" "svc" "attempt-1"))]
      (is (:started s))
      (is (seq (:members (await-members (:id enc) #(seq (:members %))))))
      (is (= {:running true} (launch/exit-of dir)))
      (is (contains? (:live (enclosure/live launch/call!)) (:id enc)))
      (is (= {:ended true} (enclosure/end! launch/call! (:id enc))))
      (Thread/sleep 300)
      (is (= {:exit 143} (launch/exit-of dir)) "SIGTERM forwarded to the program, its exit kept"))))

(deftest a-service-whose-wrapper-has-kept-no-pid-yet-reads-running
  ;; The wrapper keeps its pid once its driver and its interpreter are up; until then the start was
  ;; answered and nothing of it is gone. Stood in for by a process that never keeps one.
  (binding [launch/*recorder* committed]
    (let [spawned (atom nil)]
      (with-redefs-fn {#'launch/spawn! (fn [& _] (reset! spawned (.start (ProcessBuilder. ["sleep" "30"]))))}
        #(launch/start-service! {:id "slow" :attempt 1 :session "s1" :argv ["true"]}
                                (enclosure/make {:kind :session :id "s1"} :session {})))
      (let [^Process p @spawned
            dir (io/file *root* "launch" "jobs" "slow" "attempt-1")]
        (try
          (is (not (.exists (io/file dir "pid"))))
          (is (= {:running true} (launch/exit-of (str dir))))
          (finally (.destroyForcibly p) (.waitFor p)))
        (is (= {:unrecorded true} (launch/exit-of (str dir))) "gone before it kept anything")))))

(deftest an-owned-process-speaks-over-its-pipes
  (binding [launch/*recorder* committed]
    (let [enc (enclosure/make {:kind :operator :id "c"} :operator {})
          s   (launch/start-owned! enc ["sh" "-c" "read x; echo got $x"]
                                   {:in :pipe :out :pipe :err :kept} :caller)]
      (is (:started s))
      (with-open [w (io/writer (:in s))] (.write w "hello\n"))
      (is (= "got hello\n" (slurp (:out s))))
      (let [kept (str (:enclosure s) "/" (:pid s))
            until (+ (System/currentTimeMillis) 5000)]
        (loop [] (when (and (:running (launch/exit-of kept)) (< (System/currentTimeMillis) until))
                   (Thread/sleep 50) (recur)))
        (is (= {:exit 0} (launch/exit-of kept)))))))

(deftest a-tethered-process-starts-with-no-recorder
  (binding [launch/*recorder* nil]
    (let [s (launch/start-tethered! ["echo" "here"] {:in :kept :out :pipe :err :kept})]
      (is (:started s))
      (is (= "here\n" (slurp (:out s)))))))

(deftest a-session-enclosure-is-never-a-container
  (is (thrown? clojure.lang.ExceptionInfo
               (enclosure/make {:kind :session :id "s"} :session {:driver :container}))))

(deftest a-caller-names-no-driver-but-the-container-one
  ;; Which of the others encloses is what the host's probe found: one named past it could promise
  ;; caps this host does not enforce.
  (doseq [d [:systemd :darwin :no-such-driver]]
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"names no driver but the container one"
                          (enclosure/make {:kind :job :id "j"} :job {:driver d}))))
  (is (= :container (:driver (enclosure/make {:kind :job :id "j"} :job {:driver :container})))))

(deftest the-systemd-driver-places-by-class-alone
  (let [job  {:id "nido-jobs-job:x_0123456789abcdef.slice" :class :job :caps {:memory 100 :tasks 7}
              :owner {:kind :job :id "x"} :driver :systemd :capabilities {}}
        sess (assoc job :id "nido-sessions-session:x_0123456789abcdef.slice" :class :session :caps {}
                    :owner {:kind :operator :id "c"})
        argv (fn [e] (:argv ((:wrap systemd/driver) e ["prog"])))]
    (is (some #{"--slice=nido-jobs-job:x_0123456789abcdef.slice"} (argv job)))
    (is (some #{"MemoryMax=100"} (argv job)))
    (is (some #{"TasksMax=7"} (argv job)))
    (is (str/includes? (str/join " " (argv job)) "echo 900 > /proc/self/oom_score_adj"))
    (is (not-any? #(str/starts-with? % "MemoryMax") (argv sess)) "a session is uncapped")
    (is (str/includes? (str/join " " (argv sess)) "echo 200 > /proc/self/oom_score_adj")
        "a project-wide cluster owned by the operator is placed by its :session class")
    (is (= "prog" (peek (argv job))))
    (is ((:owns? systemd/driver) (:id job)))
    (is (not ((:owns? systemd/driver) "nido-jobs.slice")))))

(deftest the-systemd-driver-holds-an-adopted-enclosure-to-its-caps
  ;; [placement-is-platforms]: adopting a live process into an Enclosure places it under that
  ;; Enclosure's caps — the driver's to do, never its caller's.
  (let [me    (.pid (java.lang.ProcessHandle/current))
        job   {:id "nido-jobs-verb:x_0123456789abcdef.slice" :class :job :caps {:memory 100 :tasks 7}
               :owner {:kind :verb :id "x"} :driver :systemd :capabilities {}}
        sess  (assoc job :id "nido-sessions-session:x_0123456789abcdef.slice" :class :session :caps {})
        adopt (fn [enc answer]
                (let [calls (atom [])]
                  [(with-redefs-fn {#'systemd/nonce     (constantly "n")
                                    #'systemd/read-proc (fn [path] (when (str/ends-with? (str path) "/cgroup")
                                                                     "0::/user.slice/x/nido-adopted-n.scope\n"))}
                     #((:adopt! systemd/driver) (fn [argv _] (swap! calls conj argv) (answer argv)) enc [me]))
                   @calls]))
        ok    (constantly {:exit 0 :out "" :err ""})
        set-property? #(= "set-property" (nth % 2 nil))]
    (let [[_ calls] (adopt job ok)
          sp (first (filter set-property? calls))]
      (is (= "nido-jobs-verb:x_0123456789abcdef.slice" (nth sp 4 nil)) "the Enclosure's slice is capped")
      (is (every? (set sp) ["MemorySwapMax=0" "MemoryMax=100" "TasksMax=7"])))
    (let [[_ calls] (adopt sess ok)]
      (is (not-any? set-property? calls) "a class its driver leaves uncapped is set nothing"))
    (let [[r _] (adopt job (fn [argv] (if (set-property? argv) {:exit 1 :out "" :err "refused"} {:exit 0 :out "" :err ""})))]
      (is (empty? (:adopted r)))
      (is (some #(str/includes? (:why %) "caps were refused") (:failed r))
          "a process its caps could not be set on is answered failed, naming why"))))

(deftest a-capped-job-enclosure-sizes-its-jvms-to-the-cap
  (let [job  {:id "nido-jobs-job:x_0123456789abcdef.slice" :class :job :caps {:memory 100}
              :owner {:kind :job :id "x"} :driver :systemd :capabilities {}}
        sess (assoc job :id "nido-sessions-session:x_0123456789abcdef.slice" :class :session :caps {})
        wrapped (fn [e] (str/join " " (:argv ((:wrap systemd/driver) e ["prog"]))))]
    (is (str/includes? (wrapped job) "-XX:MaxRAMPercentage=75") "appended to the JAVA_TOOL_OPTIONS a job runs with")
    (is (not (str/includes? (wrapped (assoc job :caps {})) "MaxRAMPercentage")) "an uncapped one sizes nothing")
    (is (str/includes? (wrapped (assoc job :caps ((:default-caps systemd/driver) :job))) "-XX:MaxRAMPercentage=30")
        "under the default cap, shared by all a Job starts, two JVMs fit")
    (is (str/includes? (wrapped sess) "NIDO_PRE_JOB_JAVA_TOOL_OPTIONS")
        "a session started beneath a job puts back what preceded the job's option")
    (testing "the script runs: a job appends, a session beneath it restores"
      (let [run (fn [e cmd env] (:out (launch/sh! {:timeout-ms 5000 :env env}
                                                  (concat (drop-while #(not= "sh" %) (:argv ((:wrap systemd/driver) e ["sh" "-c" cmd])))))))
            ;; the wrapped argv after systemd-run's own: sh -c <rank script> sh <argv…>
            ;; As the outermost job: the one this suite may itself run in has kept its own already.
            jobbed (run job "echo \"$JAVA_TOOL_OPTIONS|${NIDO_PRE_JOB_JAVA_TOOL_OPTIONS-unset}\""
                        {"JAVA_TOOL_OPTIONS" "-Da=1" "NIDO_PRE_JOB_JAVA_TOOL_OPTIONS" nil})]
        (is (= "-Da=1 -XX:MaxRAMPercentage=75|x-Da=1\n" jobbed))))))

(deftest the-systemd-probe-encloses-only-where-its-scope-ran
  (let [calls (atom [])
        call  (fn [answer] (fn [argv _] (swap! calls conj argv) (answer argv)))]
    (with-redefs-fn {#'systemd/available? (constantly true)}
      (fn []
        (is (= {:encloses true} ((:probe! systemd/driver) (call (constantly {:exit 0 :out "" :err ""})))))
        (is (some #(and (= "set-property" (nth % 2 nil)) (some #{"MemoryMax=48G"} %)) @calls)
            "the jobs' slice takes its ceiling first")
        (is (some #(some #{"true"} %) @calls) "then a scope carrying every :job property runs `true`")
        (is (:why ((:probe! systemd/driver) (call (fn [argv] (if (some #{"true"} argv) {:timed-out true} {:exit 0 :out "" :err ""})))))
            "a probe scope that does not answer within 10s declines the driver")))))

(deftest an-enclosure-made-before-the-launcher-is-loaded-is-never-kernel-enforced
  (let [host  @#'enclosure/host
        port  @#'enclosure/call-port
        kept  @host
        bound @port
        asked (atom 0)
        made  #(:driver (enclosure/make {:kind :job :id "j"} :job {}))]
    (try
      (with-redefs-fn {#'enclosure/systemd-host? (constantly true)
                       #'enclosure/decide-host   (fn [_] (swap! asked inc) :systemd)}
        (fn []
          (reset! host nil)
          (reset! port nil)
          (is (= :darwin (made)) "a user manager is there, but nothing probed it")
          (reset! port (constantly {:exit 0}))
          (is (= [:systemd :systemd] [(made) (made)]) "the choice made before was not kept")
          (is (= 1 @asked) "probed once")))
      (finally (reset! host kept) (reset! port bound)))))

(deftest a-bounded-call-s-deadline-covers-draining-its-output
  (let [t0 (System/currentTimeMillis)
        r  (launch/call! ["sh" "-c" "sleep 30 & echo started"] {:timeout-ms 1500})]
    (is (:timed-out r) "a descendant left holding its output keeps it past its deadline: timed out")
    (is (< (- (System/currentTimeMillis) t0) 10000) "answered at its deadline, not when the descendant ends")))

(deftest a-macos-job-runs-niced-never-in-the-background-policy
  (let [was (System/getProperty "os.name")
        d   @(requiring-resolve 'nido.platform.enclosure.darwin/driver)]
    (try
      (System/setProperty "os.name" "Mac OS X")
      (is (= ["/usr/bin/nice" "-n" "10" "true"]
             (:argv ((:wrap d) {:id "nido-enc-job-0000000000000000" :class :job} ["true"])))
          "a :job process yields to the person's work, its performance cores still eligible")
      (is (= ["true"] (:argv ((:wrap d) {:id "nido-enc-operator-0000000000000000" :class :operator} ["true"])))
          "an :operator process runs at its launcher's priority")
      (finally (System/setProperty "os.name" was)))))

(deftest the-userland-driver-runs-no-macos-command-off-macos
  (let [was (System/getProperty "os.name")
        d   @(requiring-resolve 'nido.platform.enclosure.darwin/driver)
        seen (atom nil)]
    (try
      (System/setProperty "os.name" "Linux")
      (is (= ["true"] (:argv ((:wrap d) {:id "nido-enc-job-0000000000000000" :class :job} ["true"])))
          "a Linux host whose systemd driver declined starts its Job at its launcher's priority")
      ((:members d) (fn [argv _] (reset! seen argv) {:exit 0 :out ""}) "nido-enc-job-0000000000000000")
      (is (not-any? #{"-axwwE"} @seen) "and reads membership with procps' own flags")
      (finally (System/setProperty "os.name" was)))))

(deftest the-userland-driver-samples-an-enclosure-from-the-listing-that-finds-its-members
  (let [d     @(requiring-resolve 'nido.platform.enclosure.darwin/driver)
        id    "nido-enc-job-0000000000000000"
        calls (atom 0)
        ;; the %cpu column as ps prints it under a locale whose decimal sign is a comma
        out   (str "  10     1    10   2048   1,5 /bin/a NIDO_ENCLOSURE=" id "\n"
                   "  11    10    10   1024   0.7 /bin/b\n"
                   "  12     1    12   4096   9.0 /bin/c\n")
        call  (fn [_ _] (swap! calls inc) {:exit 0 :out out :err ""})]
    (is (= {:members [10 11]} ((:members d) call id)))
    (reset! calls 0)
    (is (= {:usage {:mem-bytes {:value (* 3 1024 1024) :partial true} :cpu-pct {:value 2 :partial true}}}
           ((:sample d) call id)))
    (is (= 1 @calls) "one listing, not one to find the members and one to measure them")
    (is (= {:usage {}} ((:sample d) call "nido-enc-job-1111111111111111")) "no member, nothing used")
    (is (:unavailable ((:sample d) (constantly {:timed-out true}) id)) "a listing that did not answer says so")))

(deftest a-bounded-call-ends-what-it-left-in-its-group-whatever-it-was-seen-to-start
  (let [marker (str *root* "/left-pid")
        r      (launch/call! ["sh" "-c" (str "sleep 30 & echo $! > " marker)] {:timeout-ms 1500})]
    (is (:timed-out r) "the child it left holds its output past the deadline")
    (let [pid (parse-long (str/trim (slurp marker)))]
      (Thread/sleep 300)
      (is (not (some-> (java.lang.ProcessHandle/of pid) (.orElse nil) .isAlive))
          "ended with the call's group, though the call exited before any snapshot saw it"))))

(deftest a-bounded-call-reading-a-stdin-that-is-no-terminal-keeps-its-group
  ;; This process's stdin is a pipe here, as it is inside every Attempt: a call that inherits it
  ;; still runs in a group of its own, and its deadline ends what it left behind.
  (let [marker (str *root* "/left-pid-inherit")
        r      (launch/call! ["sh" "-c" (str "sleep 30 & echo $! > " marker)] {:timeout-ms 1500 :in :inherit})]
    (is (:timed-out r) "the child it left holds its output past the deadline")
    (let [pid (parse-long (str/trim (slurp marker)))]
      (Thread/sleep 300)
      (is (not (some-> (java.lang.ProcessHandle/of pid) (.orElse nil) .isAlive))
          "ended with the call's group, though the call exited before any snapshot saw it"))))

(deftest an-owned-process-inherits-no-job-identity
  (let [seen (atom nil)]
    (with-redefs [launch/spawn! (fn [_ env _ _] (reset! seen env) {:host-refused "not started in this test"})]
      (binding [launch/*recorder* committed]
        (launch/start-owned! (enclosure/make {:kind :operator :id "c"} :operator {}) ["true"]
                             {:in :kept :out :kept :err :kept} :caller)))
    (is (= {"NIDO_CORE_JOB" nil "NIDO_CORE_WS" nil "NIDO_CORE_WORK" nil}
           (select-keys @seen ["NIDO_CORE_JOB" "NIDO_CORE_WS" "NIDO_CORE_WORK"])))))

(deftest a-tethered-process-s-group-is-gone-before-its-wrapper-exits
  (let [marker (str *root* "/grandchild")
        argv   (#'launch/wrapper-argv "" {:lock 0 :piddir 0 :tether 1 :refusals 0 :in :kept :out :kept :err :kept}
                                      nil
                                      ["sh" "-c" (str "trap '' TERM; (trap '' TERM; exec sleep 60) & echo $! > " marker "; wait")])
        parent (.start (doto (ProcessBuilder. ^java.util.List (into ["sh" "-c" "\"$@\" & echo $!; wait" "sh"] argv))
                         (.redirectError java.lang.ProcessBuilder$Redirect/DISCARD)))
        wrapper (parse-long (str/trim (.readLine (io/reader (.getInputStream parent)))))
        alive? #(boolean (some-> (java.lang.ProcessHandle/of %) (.orElse nil) .isAlive))]
    (try
      (let [until (+ (System/currentTimeMillis) 5000)]
        (while (and (not (fs/exists? marker)) (< (System/currentTimeMillis) until)) (Thread/sleep 50)))
      (let [grandchild (parse-long (str/trim (slurp marker)))]
        (.destroyForcibly parent)
        (let [until (+ (System/currentTimeMillis) 15000)]
          (while (and (alive? wrapper) (< (System/currentTimeMillis) until)) (Thread/sleep 100)))
        (is (not (alive? wrapper)) "its wrapper ends once its caller is gone")
        (is (not (alive? grandchild)) "and only once a descendant that ignored SIGTERM was killed"))
      (finally (.destroyForcibly parent)))))

(deftest an-attempt-s-usage-is-kept-from-while-it-lived
  (binding [launch/*recorder* committed]
    (let [s (launch/start-attempt! {:id "j9" :attempt 1 :argv ["sh" "-c" "sleep 6"]} (job-enclosure "j9"))]
      (is (= {:ended :exited :exit 0} (launch/await-outcome! s)))
      (is (seq (:usage (launch/kept-record "j9" 1)))
          "what its Enclosure was sampled at while it lived outlasts its end"))))

;; ── the caller's Enclosure [bounded-call-in-caller-enclosure] ────────────────

(defn- placed-in
  "Run `f` as a process started inside no Enclosure, whose composition root bound `port`."
  [port f]
  (with-redefs [launch/inherited-enclosure (constantly nil)]
    (binding [launch/*enclosure* port]
      (f))))

(def ^:private bb-path
  (-> (java.lang.ProcessHandle/current) .info .command (.orElse "bb")))

(deftest a-verb-s-bounded-call-runs-inside-its-operator-enclosure
  (let [enc (enclosure/make {:kind :operator :id "operator:clutch"} :operator {})]
    (placed-in
     (delay enc)
     (fn []
       (is (= (str (:id enc) "\n") (:out (launch/call! ["sh" "-c" "echo $NIDO_ENCLOSURE"] {:timeout-ms 5000})))
           "the call carries its Enclosure's id, so what it starts is in it too")
       (testing "and is found among that Enclosure's members while it runs"
         (let [pid  (promise)
               call (future (launch/call! [bb-path "-e" "(Thread/sleep 6000)"]
                                          {:timeout-ms 20000 :on-start #(deliver pid (.pid ^java.lang.ProcessHandle %))}))
               m    (await-members (:id enc) #(some #{(deref pid 5000 nil)} (:members %)))]
           (is (some #{(deref pid 5000 nil)} (:members m)))
           (enclosure/end! launch/call! (:id enc))
           (deref call 20000 nil)))))))

(deftest a-bounded-call-in-no-enclosure-is-refused
  (placed-in
   nil
   (fn []
     (let [r (launch/call! ["true"] {:timeout-ms 5000})]
       (is (= :unenclosed (:refused r)))
       (is (:not-started r))
       (is (str/includes? (:message r) "no Enclosure")))
     (is (= 127 (:exit (launch/sh! {:timeout-ms 5000} "true"))) "answered as a start that did not happen")))
  (testing "nor where the root's Enclosure could not be made"
    (placed-in
     (delay (throw (ex-info "no host driver" {})))
     #(let [r (launch/call! ["true"] {:timeout-ms 5000})]
        (is (= :unenclosed (:refused r)))
        (is (str/includes? (:message r) "no host driver"))))))

(deftest a-process-started-in-an-enclosure-calls-inside-it
  (with-redefs [launch/inherited-enclosure (constantly "nido-enc-job-0123456789abcdef")]
    (binding [launch/*enclosure* nil]
      (is (= "nido-enc-job-0123456789abcdef\n"
             (:out (launch/call! ["/bin/sh" "-c" "echo $NIDO_ENCLOSURE"] {:timeout-ms 5000 :clear-env? true})))
          "its call carries the Enclosure it inherited, even with its environment cleared"))))

(deftest the-desk-without-a-clutch-calls-in-no-enclosure
  (let [declared @#'launch/desk-without-clutch]
    (try
      (placed-in
       nil
       (fn []
         (launch/desk-unenclosed!)
         (is (= {:exit 0 :out "" :err ""} (launch/call! ["true"] {:timeout-ms 5000})))))
      (finally (reset! declared false)))))

(deftest every-verb-s-root-binds-its-clutch-s-operator-enclosure
  ;; This process runs under bb.edn's :init, as every verb, the dashboard and the intake host do.
  (let [enc (let [p launch/*enclosure*] (if (delay? p) @p p))]
    (is (= :operator (:class enc)))
    (is (= {:kind :operator :id "operator:clutch"} (:owner enc)))))

(deftest a-handoff-into-an-enclosure-starts-its-program-inside-it
  ;; A running process cannot be moved into an Enclosure: the program it hands its terminal to is
  ;; started inside it, wrapped by its driver, once its Owner is durable [session-enclosure].
  (let [enc  (enclosure/make {:kind :session :id "session:nido/i"} :session {})
        exec (atom nil)]
    (with-redefs [babashka.process/exec (fn [argv] (reset! exec argv) :replaced)]
      (binding [launch/*recorder* committed]
        (launch/exec! ["claude" "--x"] "/wt" enc)
        (let [argv @exec]
          (is (some #{(str "NIDO_ENCLOSURE=" (:id enc))} argv) "it carries its Enclosure's id")
          (is (some #{"NIDO_CORE_JOB"} argv) "and no Job identity of its starter's")
          (is (= ["claude" "--x"] (take-last 2 argv)) "the program runs last")
          (is (some #{(first (:argv (enclosure/wrap enc ["claude" "--x"])))} argv)
              "under its driver's wrap")
          (is (some #{"/wt"} argv) "run in its directory")))
      (testing "an Owner the core does not hold starts nothing"
        (reset! exec nil)
        (binding [launch/*recorder* {:owner (fn [_] {:recorded :refused :reason :owner-not-held})}]
          (is (thrown? clojure.lang.ExceptionInfo (launch/exec! ["claude"] "/wt" enc)))
          (is (nil? @exec)))))))

(deftest a-bound-enclosure-authorizes-no-call-until-its-owner-is-durable
  ;; [owned-before-it-exists]: binding an Enclosure is not owning one — the recorder port answers
  ;; for its Owner before the first bounded call runs in it.
  (let [enc (enclosure/make {:kind :operator :id "operator:unrecorded"} :operator {})]
    (doseq [[why rec] [[:refused {:owner (fn [_] {:recorded :refused :reason :owner-not-held})}]
                       [:unreachable {:owner (fn [_] {:recorded :unreachable :cause "no core"})}]
                       [:unbound nil]]]
      (binding [launch/*recorder* rec]
        (placed-in (delay enc)
                   #(let [r (launch/call! ["true"] {:timeout-ms 5000})]
                      (is (:not-started r) (str why))
                      (is (str/includes? (str (:message r)) "not confirmed durable") (str why))))))
    (testing "and runs it once the recorder answers it committed"
      (binding [launch/*recorder* {:owner (fn [_] {:recorded :committed :position 0 :committed-at 1})}]
        (placed-in (delay enc)
                   #(is (= 0 (:exit (launch/call! ["true"] {:timeout-ms 5000})))))))))

(deftest the-setup-call-runs-enclosed-before-its-owner-is-durable
  ;; [operator-enclosure]: the one call that opens a clutch's store and records its operator runs
  ;; before any Owner could be answered for — inside its Enclosure all the same; nothing else does.
  (let [enc (enclosure/make {:kind :operator :id "operator:unset-up"} :operator {})
        rec {:owner (fn [_] {:recorded :unreachable :cause "no core"})}]
    (binding [launch/*recorder* rec]
      (placed-in (delay enc)
                 (fn []
                   (binding [launch/*bootstrapping* true]
                     (is (= (str (:id enc) "\n")
                            (:out (launch/call! ["sh" "-c" "echo $NIDO_ENCLOSURE"] {:timeout-ms 5000})))
                         "it runs, carrying its Enclosure's id"))
                   (testing "and every other call is asked about its Owner"
                     (let [r (launch/call! ["true"] {:timeout-ms 5000})]
                       (is (:not-started r))
                       (is (str/includes? (str (:message r)) "not confirmed durable")))))))))

(deftest a-darwin-enclosure-s-members-stop-at-another-enclosure
  ;; [host-protections-kept] [nested-work-runs-on-its-allocation]: a Job opened from inside this
  ;; Enclosure, and a Session's service started beneath it, are their own Enclosures' members alone,
  ;; with everything under them; an untagged helper is this one's.
  (let [members-of @(requiring-resolve 'nido.platform.enclosure.darwin/members-of)
        a "nido-enc-job-aaaaaaaaaaaaaaaa" b "nido-enc-job-bbbbbbbbbbbbbbbb" s "nido-enc-session-cccccccccccccccc"
        procs [{:pid 10 :ppid 1  :pgid 10 :tag a}     ; the Attempt
               {:pid 11 :ppid 10 :pgid 10 :tag nil}   ; an untagged helper (an Apple binary)
               {:pid 12 :ppid 11 :pgid 10 :tag a}
               {:pid 20 :ppid 10 :pgid 20 :tag b}     ; a child Job
               {:pid 21 :ppid 20 :pgid 20 :tag nil}   ; its Apple-binary member
               {:pid 22 :ppid 21 :pgid 22 :tag b}
               {:pid 30 :ppid 12 :pgid 30 :tag s}     ; a Session's service
               {:pid 31 :ppid 30 :pgid 31 :tag nil}]] ; under it
    (is (= [10 11 12] (members-of procs a)))
    (is (= [20 21 22] (members-of procs b)))
    (is (= [30 31] (members-of procs s)))))

(defn- calls-from-a-removed-start-dir
  "What a child bb, started in a fresh directory that it then removes — and, with `recreate?`, makes
   again at the same path — reads back from /bin/pwd run through both of the launcher's starts."
  [recreate?]
  (let [start (str (fs/canonicalize (fs/create-temp-dir {:prefix "launch-start"})))
        bb    (.orElse (.command (.info (java.lang.ProcessHandle/current))) "bb")
        cp    ((requiring-resolve 'babashka.classpath/get-classpath))
        script (pr-str
                `(do (require '[nido.platform.launch])
                     (let [d# (System/getProperty "user.dir")]
                       (.delete (java.io.File. d#))
                       (when ~recreate? (.mkdir (java.io.File. d#))))
                     (let [called#  (@#'nido.platform.launch/run-call ["/bin/pwd"] {:timeout-ms 10000} {})
                           spawned# (@#'nido.platform.launch/spawn! ["/bin/pwd"] {} nil
                                     {:in :pipe :out :pipe :err :pipe})]
                       (prn {:call  (select-keys called# [:exit :out :err :not-started :message])
                             :spawn {:exit (.waitFor ^Process spawned#)
                                     :out  (slurp (.getInputStream ^Process spawned#))}}))))]
    (try
      (let [r @(p/process {:dir start :out :string :err :string} bb "-cp" cp "-e" script)]
        (assoc (try (read-string (:out r)) (catch Exception _ {:unreadable (str (:out r) (:err r))}))
               :start start))
      (finally (fs/delete-tree start)))))

(deftest a-process-started-with-no-directory-runs-where-its-caller-was-started-or-at-home
  ;; [started-in-an-existing-directory]: a child inheriting a removed working directory cannot
  ;; read it back (/bin/pwd exits 1); the launcher enters its caller's start directory again by
  ;; path, and the person's home directory where that path names none.
  (testing "the caller's start directory was removed: the child runs at home"
    (let [{:keys [call spawn] :as r} (calls-from-a-removed-start-dir false)
          home (str (fs/canonicalize (System/getProperty "user.home")))]
      (is (= 0 (:exit call)) (pr-str r))
      (is (= home (str/trim (str (:out call)))))
      (is (= 0 (:exit spawn)) (pr-str r))
      (is (= home (str/trim (str (:out spawn)))))))
  (testing "the caller's start directory was made again at its path: the child runs in it"
    (let [{:keys [call spawn start] :as r} (calls-from-a-removed-start-dir true)]
      (is (= 0 (:exit call)) (pr-str r))
      (is (= start (str/trim (str (:out call)))))
      (is (= 0 (:exit spawn)) (pr-str r))
      (is (= start (str/trim (str (:out spawn))))))))

(deftest a-relative-program-is-found-in-the-directory-the-call-runs-in
  ;; [started-in-an-existing-directory]: with its caller's start directory removed, a bounded call
  ;; runs at home, and a program named relative to it is looked for there, not where it was started.
  (let [start (str (fs/canonicalize (fs/create-temp-dir {:prefix "launch-start"})))
        home  (str (fs/canonicalize (fs/create-temp-dir {:prefix "launch-home"})))
        tool  (fs/file home "tool")
        bb    (.orElse (.command (.info (java.lang.ProcessHandle/current))) "bb")
        cp    ((requiring-resolve 'babashka.classpath/get-classpath))
        script (pr-str
                `(do (require '[nido.platform.launch])
                     (System/setProperty "user.home" ~home)
                     (.delete (java.io.File. (System/getProperty "user.dir")))
                     (prn (select-keys (@#'nido.platform.launch/run-call ["./tool"] {:timeout-ms 10000} {})
                                       [:exit :out :not-started :message]))))]
    (spit tool "#!/bin/sh\necho ran\n")
    (.setExecutable tool true)
    (try
      (let [r @(p/process {:dir start :out :string :err :string} bb "-cp" cp "-e" script)
            call (try (read-string (:out r)) (catch Exception _ {:unreadable (str (:out r) (:err r))}))]
        (is (= 0 (:exit call)) (pr-str call))
        (is (= "ran" (str/trim (str (:out call))))))
      (finally (fs/delete-tree start) (fs/delete-tree home)))))

(defn- call-after-removing-own-directory
  "Run a bb process whose working directory is a fresh directory, which it removes — and, with
   `remake?`, makes again at the same path — before a bounded call of `pwd` given no :dir. Answers
   the directory, and the call's answer as the child printed it."
  [remake?]
  (let [dir  (str (fs/canonicalize (fs/create-temp-dir {:prefix "launch-cwd"})))
        conf (str (fs/absolutize "bb.edn"))
        form (pr-str `(do (require '[nido.platform.launch :as ~'l] '[babashka.fs :as ~'fs])
                          (fs/delete-tree ~dir)
                          ~@(when remake? [`(fs/create-dirs ~dir)])
                          (prn (nido.platform.launch/sh! {:timeout-ms 10000} "pwd"))))
        out  (launch/sh! {:timeout-ms 120000 :dir dir
                          :env {"NIDO_ENCLOSURE" "nido-enc-test-launch-cwd"}}
                         bb-path "--config" conf "-e" form)]
    (try [dir (read-string (str/trim (:out out)))]
         (finally (fs/delete-tree dir)))))

(defn- canonical-out [r] (str (fs/canonicalize (str/trim (str (:out r))))))

(deftest a-process-whose-directory-is-gone-still-starts-what-it-calls
  ;; [started-in-an-existing-directory]
  (testing "removed: the call runs in the user's home"
    (let [[_ r] (call-after-removing-own-directory false)]
      (is (= 0 (:exit r)) (pr-str r))
      (is (= (str (fs/canonicalize (System/getProperty "user.home"))) (canonical-out r)))))
  (testing "removed and made again at its path: the call runs in the one made again"
    (let [[dir r] (call-after-removing-own-directory true)]
      (is (= 0 (:exit r)) (pr-str r))
      (is (= dir (canonical-out r)))))
  (testing "a directory the caller gives is the one it runs in"
    (let [r (launch/call! ["pwd"] {:timeout-ms 5000 :dir *root*})]
      (is (= (str (fs/canonicalize *root*)) (canonical-out r)) (pr-str r)))))
