(ns nido.platform.process-test
  (:require
   [babashka.fs :as fs]
   [babashka.process]
   [nido.platform.launch]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing use-fixtures]]
   [nido.platform.process :as sut]))

;; These tests pin ports outside the run's clutch band, as a machine not yet adopted picks them.
;; The band's own tests put the real reading back, under a clutch of their own.
(def ^:private real-rest-of-band @#'nido.platform.process/rest-of-band)
(use-fixtures :each (fn [f] (with-redefs [nido.platform.process/rest-of-band (constantly nil)] (f))))


;; ---------------------------------------------------------------------------
;; find-available-port — browser-blocked ports
;;
;; Regression: session brian/vp-srf-ch was allocated app port 4045 (lockd).
;; The app bound it, listened on it, and answered curl with a 200, so
;; `session:status` reported "app alive / listening" and every nido surface
;; called the session healthy — while Chrome refused it outright with
;; ERR_UNSAFE_PORT. It presents as a dead session that is provably not dead.
;; ---------------------------------------------------------------------------

(defn- all-free
  "A port-free? that says yes to everything, so these tests exercise only the
   blocked-port rule and never depend on what is really listening."
  [_port]
  true)

(deftest find-available-port-skips-browser-blocked-ports-test
  (testing "walks past a blocked port even when it is free"
    (with-redefs [sut/port-free? all-free]
      (is (= 4046 (sut/find-available-port 4045 50))
          "4045 is lockd — free, bindable, and unopenable by a browser")))

  (testing "walks past a run of consecutive blocked ports"
    (with-redefs [sut/port-free? all-free]
      (is (= 5062 (sut/find-available-port 5060 50))
          "5060 sip and 5061 sips are both blocked")))

  (testing "returns an unblocked free port unchanged"
    (with-redefs [sut/port-free? all-free]
      (is (= 4100 (sut/find-available-port 4100 50)))))

  (testing "blocked and occupied compose"
    ;; 4045 blocked, 4046 occupied -> 4047.
    (with-redefs [sut/port-free? (fn [p] (not= p 4046))]
      (is (= 4047 (sut/find-available-port 4045 50)))))

  (testing "still throws when nothing is available within max-attempts"
    (with-redefs [sut/port-free? (fn [_] false)]
      (is (thrown? clojure.lang.ExceptionInfo
                   (sut/find-available-port 4100 3))))))

(deftest browser-blocked-ports-covers-nido-ranges-test
  (testing "every browser-blocked port inside the app range is listed"
    ;; App ports are drawn from [3100 5100) (see engine/pre-allocate-ports).
    ;; These are the members of Chromium's kRestrictedPorts that fall in it;
    ;; dropping any one of them reopens the trap above.
    (is (= [3659 4045 4190 4444 5060 5061]
           (sort (filter #(and (>= % 3100) (< % 5100))
                         sut/browser-blocked-ports)))))

  (testing "the X11 and irc ports inside the pg range are listed"
    ;; Per-session pg ports come from [5500 7500). Nothing points a browser at
    ;; postgres, but the allocator is shared and walks upward across ranges.
    (is (every? sut/browser-blocked-ports [6000 6566 6665 6697]))))

(deftest host-boot-keeps-its-identity-when-the-clock-moves-the-boot-time
  ;; macOS moves kern.boottime when it corrects the clock; on 2026-10-27 one boot read as
  ;; ...351 then ...352, and a daemon restart took it for a new boot.
  (let [sec (atom 1792861351)
        out (fn [_ & args]
              {:out (case (last args)
                      "kern.boottime"        (str "{ sec = " @sec ", usec = 971631 } Sat Oct 24 19:02:31 2026")
                      "kern.bootsessionuuid" "7C20755B-EE3A-4A46-B5BB-FA3BD0F0FFA1\n")})]
    (with-redefs [nido.platform.launch/sh! out
                  fs/exists?             (constantly false)] ; a host without /proc
      (let [a (sut/host-boot)]
        (swap! sec inc)
        (let [b (sut/host-boot)]
          (is (= "7C20755B-EE3A-4A46-B5BB-FA3BD0F0FFA1" (:id a) (:id b)))
          (is (= "2026-10-24T17:02:31Z" (:began-at a))))))
    (testing "an unreadable boot session is an unknown boot, not one named by its time"
      (with-redefs [fs/exists?             (constantly false)
                    nido.platform.launch/sh! (fn [_ & args]
                                             {:out (if (= "kern.boottime" (last args))
                                                     "{ sec = 1792861351, usec = 0 }" "")})]
        (is (nil? (sut/host-boot)))))))

(deftest on-linux-the-boot-and-load-come-from-proc
  (let [files {"/proc/sys/kernel/random/boot_id" "a8233b50-fb6b-48ed-8221-ab61a7310362\n"
               "/proc/stat"                      "cpu  1 2 3\nbtime 1795023206\nprocesses 9\n"
               "/proc/loadavg"                   "0.52 0.58 0.59 1/563 98271\n"}]
    (with-redefs [fs/exists?         (fn [p] (contains? files (str p)))
                  fs/read-all-bytes  (fn [p] (.getBytes ^String (get files (str p)) "UTF-8"))
                  nido.platform.launch/sh! (fn [& _] (throw (ex-info "no sysctl on Linux" {})))]
      (is (= {:id "a8233b50-fb6b-48ed-8221-ab61a7310362" :began-at "2026-11-18T17:33:26Z"}
             (sut/host-boot)))
      (is (= 0.52 (sut/load-average))))))

;; ---------------------------------------------------------------------------
;; wait-within! — a wall clock on a launched process

(deftest a-process-past-its-budget-is-killed-and-says-so
  (let [proc (.start (ProcessBuilder. ["sleep" "30"]))
        t0   (System/currentTimeMillis)
        out  (sut/wait-within! proc 200)]
    (is (:timed-out? out))
    (is (not (.isAlive proc)))
    (is (< (- (System/currentTimeMillis) t0) 15000) "killed on SIGTERM, not waited out")))

(deftest a-process-inside-its-budget-answers-its-own-exit
  (is (= {:exit 3 :timed-out? false}
         (sut/wait-within! (.start (ProcessBuilder. ["sh" "-c" "exit 3"])) 10000)))
  (is (= {:exit 0 :timed-out? false}
         (sut/wait-within! (.start (ProcessBuilder. ["true"])) nil))
      "nil is no limit"))

(deftest a-pid-s-start-tells-its-process-from-a-later-one
  (let [me (.pid (java.lang.ProcessHandle/current))]
    (testing "a running process answers when it started"
      (is (<= (sut/process-started me) (System/currentTimeMillis))))
    (testing "a pid nothing runs under is gone, not unknown"
      (let [p   (.start (ProcessBuilder. ["true"]))
            pid (.pid p)]
        (.waitFor p)
        (is (= :gone (sut/process-started pid)))))))

;; ---------------------------------------------------------------------------
;; placement — the argv that places a command, and the readings around it
;; ---------------------------------------------------------------------------

(defn- props [argv]
  (set (map second (filter #(= "-p" (first %)) (partition 2 1 argv)))))

(deftest a-job-is-placed-capped-in-the-jobs-slice-at-rank-900
  (let [owner {:kind :run :parts ["nido/ws-1" "t 1" "2"]}
        argv (sut/placement-argv "systemd-run" :job {:memory-max "12G" :tasks-max 8000} owner)
        script (nth argv (- (count argv) 2))
        unit (some #(second (re-matches #"--unit=(.*)" %)) argv)]
    (is (= ["systemd-run" "--user" "--scope"] (take 3 argv)))
    (is (some #{"--expand-environment=no"} argv) "the command reaches the job verbatim")
    (is (= owner (sut/scope-owner unit)) "the scope is named for its owner")
    (is (some #{"--description=nido run [\"nido/ws-1\" \"t 1\" \"2\"]"} argv)
        "and described by it in full")
    (is (some #{"--slice=nido-jobs.slice"} argv))
    (is (= #{"IOAccounting=yes" "MemoryMax=12G" "MemorySwapMax=0" "OOMPolicy=kill" "TasksMax=8000"} (props argv)))
    (is (re-find #"^echo 900 > /proc/self/oom_score_adj" script))
    (is (str/includes? script "-XX:MaxRAMPercentage=75") "the job's JVMs size to its cap")
    (is (str/includes? script "${JAVA_TOOL_OPTIONS:+$JAVA_TOOL_OPTIONS }") "appended to any it has")
    (is (= ["--" "sh" "-c" script "sh"] (take-last 5 argv)) "then the command's own argv, verbatim")))

(deftest a-session-is-placed-uncapped-in-the-sessions-slice-at-rank-200
  (let [argv (sut/placement-argv "systemd-run" :session {} {:kind :service :parts ["i" "repl"]})
        script (nth argv (- (count argv) 2))]
    (is (some #{"--slice=nido-sessions.slice"} argv))
    (is (= #{"IOAccounting=yes" "OOMPolicy=continue"} (props argv))
        "no memory cap, and one OOM kill stops nothing else")
    (is (re-find #"^echo 200 > /proc/self/oom_score_adj" script))))

(defn- jvm-options-through
  "The JAVA_TOOL_OPTIONS a command sees when started through `placements` in turn, outermost
   first, from an environment whose JAVA_TOOL_OPTIONS is `jto` (nil: unset)."
  [jto placements]
  (let [script (fn [p] (let [argv (sut/placement-argv "systemd-run" p {:memory-max "1G"} nil)]
                         (nth argv (- (count argv) 2))))
        argv (concat (mapcat (fn [p] ["sh" "-c" (script p) "sh"]) placements)
                     ["sh" "-c" "printf %s \"${JAVA_TOOL_OPTIONS-UNSET}\""])
        env (cond-> (into {} (remove (fn [[k]] (#{"JAVA_TOOL_OPTIONS" "NIDO_PRE_JOB_JAVA_TOOL_OPTIONS"} k)))
                          (System/getenv))
              jto (assoc "JAVA_TOOL_OPTIONS" jto))]
    (:out (apply babashka.process/shell {:out :string :env env} argv))))

(deftest a-session-started-beneath-a-job-gets-back-the-jvm-options-it-preceded
  ;; Regression: a session a run started inherited the run's MaxRAMPercentage=75, so its uncapped
  ;; JVMs sized their default heap to three quarters of the host.
  (is (= "-Xss1m -XX:MaxRAMPercentage=75" (jvm-options-through "-Xss1m" [:job])) "a job appends it")
  (doseq [jto [nil "" "-Xss1m"]]
    (is (= (if (nil? jto) "UNSET" jto) (jvm-options-through jto [:job :session]))
        "a session beneath a job sees what preceded the job")
    (is (= (if (nil? jto) "UNSET" jto) (jvm-options-through jto [:job :job :session]))
        "and beneath a job beneath a job, what preceded them both")
    (is (= (if (nil? jto) "UNSET" jto) (jvm-options-through jto [:session])) "a session alone changes nothing"))
  (is (= "-XX:MaxRAMPercentage=75" (jvm-options-through nil [:job :session :job]))
      "a job beneath a session sizes to its own cap again"))

(deftest the-three-ranks-and-the-jobs-ceiling
  (is (= {:job 900 :session 200} sut/ranks))
  (is (= {"MemoryHigh" "40G" "MemoryMax" "48G" "MemorySwapMax" "0"} sut/jobs-slice-limits)))

(deftest no-manager-places-nothing
  (is (false? (sut/placement-available? nil {:memory-max "1G"})))
  (is (false? (sut/placement-available? "/nonexistent/systemd-run" {:memory-max "1G"})))
  (is (false? (sut/placement-available? "false" {:memory-max "1G"}))))

(deftest a-jobs-slice-that-refuses-its-ceiling-places-nothing
  ;; Regression: the probe dropped ensure-jobs-slice!'s answer, so jobs were placed in a slice
  ;; with no ceiling whenever the manager refused it.
  (with-redefs [sut/ensure-jobs-slice! (constantly false)]
    (is (false? (sut/placement-available? "true" {:memory-max "1G"}))
        "a job scope that starts does not make up for a slice without its ceiling"))
  (with-redefs [sut/ensure-jobs-slice! (constantly true)]
    (is (true? (sut/placement-available? "true" {:memory-max "1G"})) "both hold: jobs are placed")))

(deftest a-scope-name-is-a-unit-name-and-never-repeats
  (let [o {:kind :fukan :parts ["check" "/w"]}
        a (sut/scope-name o) b (sut/scope-name o)]
    (is (re-matches #"nido-fukan-check-\\x2fw-[0-9a-f]{16}\.scope" a))
    (is (re-matches #"[A-Za-z0-9:_.\\-]+" a) "only characters a unit name may hold")
    (is (not= a b))))

(def ^:private owners
  "An owner of every kind place and adopt! take, a :pg one in each of the four homes."
  [{:kind :run     :parts ["nido/ws-20261130-dc4f70" "turn 1 first" "3"]}
   {:kind :agent   :parts ["run-20261130-abc"]}
   {:kind :agent   :parts [""]}
   {:kind :service :parts ["brian--feature-x" "repl"]}
   {:kind :service :parts ["brian--a" "repl-front"]}
   {:kind :pg      :parts ["state" "brian--a"]}
   {:kind :pg      :parts ["shared" "brian"]}
   {:kind :pg      :parts ["templates" "brian"]}
   {:kind :pg      :parts ["test-pg" "brian"]}
   {:kind :fukan   :parts ["check" "/home/u/Code/nido-worktrees/a b-c"]}
   {:kind :run     :parts ["p/ws" "ünïcode ✓ \\x41 -- \"q\"" "1"]}])

(deftest the-name-gives-back-the-owner
  (doseq [o owners]
    (let [n (sut/scope-name o)]
      (is (<= (count n) 255))
      (is (= o (sut/scope-owner n)) (str "full form round-trips: " n))
      (is (= o (sut/scope-owner (str "/user.slice/user@1000.service/nido.slice/nido-jobs.slice/" n)))
          "read off a cgroup path by its last segment"))))

(deftest an-over-long-owner-is-shortened-and-marked-never-misattributed
  (let [long-path (apply str "/home/u/" (repeat 300 "d"))
        o {:kind :fukan :parts ["check" long-path]}
        n (sut/scope-name o)
        r (sut/scope-owner n)]
    (is (<= (count n) 255))
    (is (str/starts-with? n "nido_s-fukan-"))
    (is (= :fukan (:kind r)))
    (is (true? (:shortened r)))
    (is (not (contains? r :parts)) "no :parts, so no reader takes it for a full owner")
    (is (re-matches #"[0-9a-f]{16}" (:digest r)))
    (is (= (:digest r) (:digest (sut/scope-owner (sut/scope-name o)))) "one owner, one digest")
    (is (not= (:digest r) (:digest (sut/scope-owner (sut/scope-name (update o :parts conj "x"))))))))

(deftest a-name-nido-did-not-build-has-no-owner
  (doseq [u ["nido-core.service" "nido-intake.service" "session-3.scope" "init.scope"
             "nido-run-0123456789abcdef.scope"                 ; the digest name a run carried before
             "nido-session-0123456789abcdef0123456789abcdef.scope" ; the random name a session carried
             "nido-run-a-b-XYZ.scope" "nido-run-a\\x2-0123456789abcdef.scope"
             "nido-run-\\x41-0123456789abcdef.scope"           ; an escape scope-name never writes
             "nido_s-run-a-nothex-0123456789abcdef.scope" "" "nido-.scope"]]
    (is (nil? (sut/scope-owner u)) u)))

(deftest place-uses-the-callers-systemd-run-and-the-owner
  (let [argv (sut/place :job {:systemd-run "/x/systemd-run" :memory-max "1G"} {:kind :agent :parts ["r"]})]
    (is (= "/x/systemd-run" (first argv)))
    (is (not-any? #(str/includes? % ":systemd-run") argv) "the probed path is not a property")
    (is (= {:kind :agent :parts ["r"]}
           (sut/scope-owner (some #(second (re-matches #"--unit=(.*)" %)) argv))))))

(def ^:private G (* 1024 1024 1024))

(defn- cgroup-tree!
  "Write cgroups under `root`, each {path [memory.low memory.current]}."
  [root levels]
  (doseq [[cg [low cur]] levels]
    (let [d (fs/path root (subs cg 1))]
      (fs/create-dirs d)
      (spit (str (fs/path d "memory.low")) (str low))
      (spit (str (fs/path d "memory.current")) (str cur)))))

(deftest the-memory-floor-is-derived-as-the-kernel-derives-it
  (let [core "/user.slice/u.service/app.slice/nido-core.service"
        host (fn [user u app]
               {"/user.slice" [user (* 60 G)]
                "/user.slice/u.service" [u (* 60 G)]
                "/user.slice/u.service/app.slice" [app (* 20 G)]
                "/user.slice/u.service/nido.slice" [0 (* 40 G)]
                core [(* 8 G) (* 10 G)]})]
    (testing "a top-level ancestor granting none holds nothing below it, however protection passes"
      (let [root (str (fs/create-temp-dir))]
        (try (cgroup-tree! root (host 0 0 0))
             (doseq [r? [false true]]
               (is (= {:at "/user.slice" :low 0 :holds 0 :wants (* 8 G)}
                      (sut/memory-floor-blocker core root r?))))
             (finally (fs/delete-tree root)))))
    (testing "only user.slice granting: without recursive protection the first 0 cuts it off"
      (let [root (str (fs/create-temp-dir))]
        (try (cgroup-tree! root (host (* 8 G) 0 0))
             (is (= "/user.slice/u.service" (:at (sut/memory-floor-blocker core root false))))
             (finally (fs/delete-tree root)))))
    (testing "only user.slice granting, under recursive protection: app.slice gets a usage share
              beside nido.slice, and the core holds that share, not 8G"
      ;; 8G unclaimed at u.service, split app 20 : nido 40 → app.slice ~2.67G, all of it the core's.
      (let [root (str (fs/create-temp-dir))]
        (try (cgroup-tree! root (host (* 8 G) 0 0))
             (let [{:keys [at holds wants]} (sut/memory-floor-blocker core root true)]
               (is (= "/user.slice/u.service/app.slice" at))
               (is (< (* 2.6 G) holds (* 2.7 G)))
               (is (= (* 8 G) wants)))
             (finally (fs/delete-tree root)))))
    (testing "every ancestor granting: the floor holds in full"
      (let [root (str (fs/create-temp-dir))]
        (try (cgroup-tree! root (host (* 8 G) (* 8 G) (* 8 G)))
             (doseq [r? [false true]] (is (nil? (sut/memory-floor-blocker core root r?))))
             (finally (fs/delete-tree root)))))
    (testing "a core asking for no floor is named itself"
      (let [root (str (fs/create-temp-dir))]
        (try (cgroup-tree! root (assoc (host (* 8 G) (* 8 G) (* 8 G)) core [0 (* 10 G)]))
             (is (= core (:at (sut/memory-floor-blocker core root true))))
             (finally (fs/delete-tree root)))))))

(deftest a-units-cgroup-does-not-depend-on-where-its-caller-runs
  ;; Regression: from an SSH or tty login the caller sits in session-N.scope, outside
  ;; user@<uid>.service, and the unit's cgroup was not found at all — so status printed no floor.
  (let [core "/user.slice/user-1000.slice/user@1000.service/app.slice/nido-core.service"]
    (with-redefs [sut/cgroup-of (constantly "/user.slice/user-1000.slice/session-3.scope")
                  nido.platform.launch/sh! (fn [_ & argv]
                              {:exit 0 :out (if (= "nido-core.service" (last argv)) (str core "\n") "\n")})]
      (is (= core (sut/unit-cgroup "nido-core.service")) "the manager names it, from a login scope too")
      (is (nil? (sut/unit-cgroup "not-running.service")) "a unit with no cgroup has none"))))

(deftest an-adopted-pid-whose-rank-is-refused-is-named-not-adopted
  ;; Regression: a refused oom_score_adj 200 write was swallowed and the pid reported adopted, so
  ;; the upgrade never named a session process left in its scope without its rank.
  (let [me (.pid (java.lang.ProcessHandle/current))
        unit (atom nil)]
    (with-redefs [sut/scope-name (fn [_] (reset! unit "nido-session-x.scope"))
                  sut/bus-call (constantly true)
                  sut/cgroup-of (fn [_] (str "/a/" @unit))
                  spit (fn [& _] (throw (java.io.IOException. "Permission denied")))]
      (let [{:keys [adopted failed]} (sut/adopt! [me] :session {:kind :service :parts ["i" "repl"]})]
        (is (= [] adopted))
        (is (= [me] (map :pid failed)))
        (is (re-find #"oom_score_adj 200 was refused" (:why (first failed))))))))

;; ---------------------------------------------------------------------------
;; the clutch's band
;; ---------------------------------------------------------------------------

(defn- with-clutch-home
  "Call `f` with a throwaway home for the band tests' clutch, whose port ledger lives under it."
  [f]
  (let [home (str (fs/create-temp-dir {:prefix "band-home-"}))]
    (try (f home) (finally (fs/delete-tree home)))))

(deftest picks-stay-in-the-rest-of-the-band
  (with-clutch-home
   (fn [home]
  (with-redefs [nido.platform.process/rest-of-band real-rest-of-band
                nido.platform.clutch/current (constantly [:clutch {:name "t" :home home :band [31000 31010]
                                                                   :mothership? true}])]
    (testing "a declared range sharing no port with the band yields the whole rest"
      (is (<= 31001 (sut/deterministic-port "seed" 3100 5100) 31010)))
    (testing "a declared range is clipped to the band"
      (is (<= 31005 (sut/deterministic-port "seed" 31005 40000) 31010)))
    (testing "a search never leaves the band, wrapping at its top"
      (let [p (sut/find-available-port 31010 50)]
        (is (<= 31001 p 31010))))
    (testing "a band holds its top port: a pick there answers it when it is free"
      (when (sut/port-free? 31010)
        (is (= 31010 (sut/find-available-port 31010 1)))))))))

(deftest a-refused-clutch-refuses-a-pick
  (with-redefs [nido.platform.process/rest-of-band real-rest-of-band
                nido.platform.clutch/current (constantly [:refused {:why "no clutch resolved" :clutches []}])]
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"no clutch resolved"
                          (sut/deterministic-port "seed" 3100 5100)))))

(deftest a-reserved-band-is-held-until-released
  (with-clutch-home
   (fn [home]
  (let [owner (str (fs/create-temp-dir {:prefix "child-m-"}))]
    (try
      (with-redefs [nido.platform.process/rest-of-band real-rest-of-band
                    nido.platform.clutch/current (constantly [:clutch {:name "t" :home home :band [31100 31140]
                                                                           :mothership? true}])]
        (let [[lo hi] (sut/reserve-band! owner 5)]
          (is (= 5 (inc (- hi lo))) "a Band holds both its ends")
          (is (<= 31101 lo) "never the band's first port, the dashboard's")
          (is (<= hi 31140))
          (testing "neither a pick nor another reservation answers a reserved port"
            (is (not (<= lo (sut/find-available-port lo 40) hi)))
            (let [[lo2] (sut/reserve-band! (str owner "-other") 5)]
              (is (> lo2 hi))
              (sut/release-ports! (str owner "-other"))))
          (testing "an owner whose directory is gone holds nothing"
            (fs/delete-tree owner)
            (is (= lo (sut/find-available-port lo 1))))
          (sut/release-ports! owner)))
      (finally (fs/delete-tree owner)))))))

(deftest a-band-with-no-rest-answers-no-port
  ;; A one-port band is the dashboard's alone: its rest, [lo+1 lo+1), holds no port, and a pick
  ;; probing past it would answer a port of another clutch's band.
  (with-clutch-home
   (fn [home]
     (with-redefs [nido.platform.process/rest-of-band real-rest-of-band
                   nido.platform.clutch/current (constantly [:clutch {:name "t" :home home :band [31200 31200]
                                                                      :mothership? true}])
                   sut/port-free? (constantly true)]
       (is (thrown-with-msg? clojure.lang.ExceptionInfo #"holds no port"
                             (sut/find-available-port 31201 10)))
       (is (thrown-with-msg? clojure.lang.ExceptionInfo #"holds no port"
                             (sut/deterministic-port "seed" 3100 5100)))
       (is (thrown? clojure.lang.ExceptionInfo (sut/reserve-band! (str home "-child") 1)))))))

(deftest a-project-shell-carries-the-clutch-this-process-acts-for
  ;; It runs in a worktree or nido's checkout, outside the home: a nido verb under it resolves its
  ;; clutch from what it is handed, not from its cwd.
  (with-redefs [sut/inherited-env (constantly {"PATH" "/bin"})
                nido.platform.clutch/current (constantly [:clutch {:name "t" :home "/tmp/m-t" :machine "/tmp/m"}])]
    (let [env (sut/project-shell-env {"X" "1"})]
      (is (= "/tmp/m-t" (get env "NIDO_HOME")))
      (is (= "/tmp/m" (get env "NIDO_MACHINE")))
      (is (= "1" (get env "X"))))))

(deftest a-project-shell-is-the-callers-environment-its-clutch-and-what-the-call-sets
  (with-redefs [sut/inherited-env (constantly {"PATH" "/bin" "BASH_ENV" "env.sh" "ENV" "rc" "NIDO_HOME" "/other"})
                nido.platform.clutch/current (constantly [:clutch {:name "t" :home "/tmp/m-t" :machine "/tmp/m"}])]
    (is (= (merge {"PATH" "/bin"} (nido.platform.clutch/child-env) {"X" "1"})
           (sut/project-shell-env {"X" "1"}))
        "no startup file of the caller's, and nothing else added or lost")
    (is (= "mine.sh" (get (sut/project-shell-env {"BASH_ENV" "mine.sh"}) "BASH_ENV"))
        "the call may still set one")))

(deftest a-restarted-server-takes-its-held-port-again-and-strands-none
  ;; A preview's preference was taken when it first started, so it was handed another port; once
  ;; the preference is free again a restart must not move it and leave the old port held.
  (with-clutch-home
   (fn [home]
     (with-redefs [nido.platform.process/rest-of-band real-rest-of-band
                   nido.platform.clutch/current (constantly [:clutch {:name "t" :home home :band [31200 31240]
                                                                      :mothership? true}])]
       (let [owner "preview:p/s" held #(set (keep (fn [[p o]] (when (= o owner) p))
                                                  (nido.platform.io/read-edn (#'sut/port-ledger-path))))
             first-pick (with-open [_ (java.net.ServerSocket. 31205)]
                          (binding [sut/*port-owner* owner] (sut/find-available-port 31205 30)))]
         (is (not= 31205 first-pick))
         (let [again (binding [sut/*port-owner* owner] (sut/find-available-port 31205 30))]
           (is (= first-pick again) "the held port, not the preference now free")
           (is (= #{first-pick} (held))))
         (testing "a held port nothing holds open is let go of by the owner's next pick"
           (nido.platform.io/update-edn! (#'sut/port-ledger-path) #(assoc % 31230 owner))
           (binding [sut/*port-owner* owner] (sut/find-available-port 31205 30))
           (is (= #{first-pick} (held))))
         (testing "a release keeps a port a server still listens on"
           (with-open [_ (java.net.ServerSocket. (int first-pick))]
             (sut/release-ports! owner)
             (is (= #{first-pick} (held))))
           (sut/release-ports! owner)
           (is (empty? (held)))))))))

(deftest a-chats-ports-are-nobody-elses-until-they-are-let-go-of
  ;; [chat-keeps-its-ports]
  (with-clutch-home
   (fn [home]
     (with-redefs [nido.platform.process/rest-of-band real-rest-of-band
                   nido.platform.clutch/current (constantly [:clutch {:name "t" :home home :band [31300 31340]
                                                                      :mothership? true}])
                   sut/port-free? (constantly true)
                   sut/tcp-open?  (constantly false)]
       (let [pick (fn [owner port] (binding [sut/*port-owner* owner sut/*picked-ports* (atom #{})]
                                     (sut/find-available-port port 30)))]
         (is (= [31305 31310] [(pick "rt" 31305) (pick "rt" 31310)]))
         (testing "a runtime's start takes the port it prefers, never another of its servers'"
           (is (= 31310 (pick "rt" 31310)))
           (is (= 31307 (pick "rt" 31307))))
         (sut/keep-ports-for-chat! "rt" ["e1" "e2"] #{31310})
         (is (= [{:owner "chat:e1+e2" :chats ["e1" "e2"]}] (sut/chat-ports)))
         (is (= "rt" (sut/port-holder 31310)) "the port its runtime came up on again stays its own")
         (is (= 31306 (pick "other" 31305)) "a kept port is handed to nobody")
         (is (= 31306 (pick "other" 31306)))
         (sut/release-ports! "chat:e1+e2")
         (is (= [] (sut/chat-ports)))
         (is (= 31305 (pick "other" 31305))))))))
