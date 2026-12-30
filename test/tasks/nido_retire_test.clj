(ns tasks.nido-retire-test
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [nido.platform.launch :as launch]
            [tasks.nido-clutch :as clutch-task]
            [tasks.nido-retire :as retire]))

(deftest a-clutch-s-services-are-named-as-its-host-s-supervisor-knows-them
  (let [mac? (str/includes? (str/lower-case (System/getProperty "os.name")) "mac")]
    (is (= (if mac?
             ["dev.nido.brian.core" "dev.nido.brian.intake" "dev.nido.brian.dashboard"]
             ["nido-brian-core.service" "nido-brian-intake.service" "nido-brian-dashboard.service"])
           (retire/unit-names "brian")))
    (is (= (if mac? "dev.nido.core" "nido-core.service") (first (retire/unit-names nil)))
        "the legacy home's")))

(deftest a-host-attempt-runs-while-its-recorded-process-lives-and-wrote-no-exit
  (let [home (str (fs/create-temp-dir))
        p    (.start (ProcessBuilder. ["sleep" "30"]))
        pid  (.pid p)
        put! (fn [dir & [exit?]]
               (fs/create-dirs (fs/path home dir))
               (spit (str (fs/path home dir "pid")) (str pid))
               (when exit? (spit (str (fs/path home dir "exit")) "0")))]
    (try
      (put! "launch/jobs/j1/attempt-1")
      (put! "launch/jobs/j2/attempt-1" true)
      (put! "core/turns/ws/conductor-1/run-1")
      (put! "launch/jobs/session%3Abrian%2Fbrian--s1%2Frepl-front-1/attempt-1")
      (fs/create-dirs (fs/path home "launch/jobs/j3/attempt-1"))
      (spit (str (fs/path home "launch/jobs/j3/attempt-1/pid")) "999999")
      (is (= #{"launch/jobs/j1/attempt-1" "core/turns/ws/conductor-1/run-1"}
             (set (map :turn (retire/host-turns home))))
          "an Attempt that wrote its exit, one whose process is gone, and a session's service are not awaited")
      (testing "once its process ends, nothing of it runs"
        (.destroy p) (.waitFor p)
        (is (empty? (retire/host-turns home))))
      (finally (.destroy p) (fs/delete-tree home)))))

(defn- spawn!
  "A process standing in for one a record names, that ignores the signals `ignored` and exits 7 on
   SIGINT, working in `dir`. It is answered once it says it is set up: a signal sent to it before
   that is lost. No shell, which cannot trap a signal its starter ignored, as SIGINT is in a run
   started in the background."
  [ignored dir]
  (let [p (.start (doto (ProcessBuilder. ["perl" "-e" (str (apply str (map #(str "$SIG{" % "}='IGNORE'; ") ignored))
                                                           "$SIG{INT}=sub{exit 7}; $|=1; print \"ready\\n\"; select(undef,undef,undef,0.2) while 1")])
                    (.directory (fs/file dir))))]
    (when-not (= "ready" (.readLine (java.io.BufferedReader. (java.io.InputStreamReader. (.getInputStream p)))))
      (throw (ex-info "the stand-in did not start" {:ignored ignored :said (slurp (.getErrorStream p))})))
    p))

(deftest the-retire-ends-every-recorded-process-but-the-attempts-postmasters-by-fast-shutdown
  (let [home (str (fs/create-temp-dir))
        front (spawn! [] home)            ; a session's front: ends on SIGTERM
        pm    (spawn! ["TERM"] home)      ; a postmaster: its smart shutdown (SIGTERM) waits on clients
        turn  (spawn! [] home)            ; a host Attempt: awaited, never ended
        rec!  (fn [rel p] (let [f (fs/path home rel)] (fs/create-dirs (fs/parent f)) (spit (str f) (str (.pid p) "\n/x/pg-data\n"))))]
    (try
      (rec! "state/brian--s1/repl-front.pid" front)
      (rec! "test-pg/brian/pg-data/postmaster.pid" pm)
      (rec! "launch/jobs/j1/attempt-1/pid" turn)
      (let [ps (retire/host-processes home)]
        (is (= [{:pid (.pid front) :files ["state/brian--s1/repl-front.pid"] :postmaster? false :standing :recorded}
                {:pid (.pid pm) :files ["test-pg/brian/pg-data/postmaster.pid"] :postmaster? true :standing :recorded}]
               (map #(select-keys % [:pid :files :postmaster? :standing]) (sort-by :postmaster? ps)))
            "the front and the test cluster are found from their records; the Attempt is not one to end")
        (binding [retire/*grace-ms* {:term 30000 :fast 30000}]
          (with-redefs-fn {#'retire/run (fn [& argv] (let [p (.start (ProcessBuilder. ^java.util.List (vec argv)))]
                                                       (.waitFor p) {:exit (.exitValue p) :out "" :err ""}))}
            #(let [left (atom nil)]
               (with-out-str (reset! left (retire/end-processes! ps)))
               (is (empty? @left) "both ended: the postmaster by SIGINT, which a SIGTERM would not have"))))
        (is (= 7 (when (.waitFor pm 10 java.util.concurrent.TimeUnit/SECONDS) (.exitValue pm))) "the postmaster was sent SIGINT, Postgres's fast shutdown")
        (is (.isAlive turn) "the Attempt runs on, for the retire to await"))
      (finally (run! #(.destroyForcibly %) [front pm turn]) (fs/delete-tree home)))))

(deftest an-attempt-the-retire-waited-for-is-carried-with-the-exit-it-wrote
  (let [home (str (fs/create-temp-dir))]
    (try
      (fs/create-dirs (fs/path home "launch/jobs/j1/attempt-1"))
      (spit (str (fs/path home "launch/jobs/j1/attempt-1/exit")) "0\n")
      (fs/create-dirs (fs/path home "launch/jobs/j2/attempt-2"))
      (is (= [{:turn "launch/jobs/j1/attempt-1" :exit 0} {:turn "launch/jobs/j2/attempt-2" :exit nil}]
             (retire/ended-attempts home ["launch/jobs/j1/attempt-1" "launch/jobs/j2/attempt-2"])))
      (finally (fs/delete-tree home)))))

(deftest a-pure-reading-of-what-the-retire-ends
  (is (= [{:pid 6 :files ["launch/jobs/session%3Abrian%2Fbrian--s1%2Frepl-front-1/attempt-1/pid"] :postmaster? false}
          {:pid 5 :files ["shared/brian/pg-data/postmaster.pid"] :postmaster? true}]
         (retire/to-end [{:dir "core/turns/ws/t/run-1" :file "core/turns/ws/t/run-1/pid" :pid 4}
                         {:dir "launch/jobs/w%2Fj/attempt-1" :file "launch/jobs/w%2Fj/attempt-1/pid" :pid 7}
                         {:dir "shared/brian/pg-data" :file "shared/brian/pg-data/postmaster.pid" :pid 5}
                         {:file "launch/jobs/session%3Abrian%2Fbrian--s1%2Frepl-front-1/attempt-1/pid" :pid 6}]))
      "a turn's Attempt is awaited; a session's service (its front's wrapper) is ended with the session")
  (is (= ["nido-notion@mothership@/Users/p/.nido/homes/mothership" "nido-notion"]
         (retire/keychain-items "nido-notion" "mothership" "/Users/p/.nido/homes/mothership"))))

(deftest the-person-s-agents-are-named-by-their-program-never-by-a-pattern-in-their-arguments
  (let [ps (str "  101 /Users/p/.local/bin/claude --dangerously-skip-permissions\n"
                "  102 node /opt/homebrew/lib/node_modules/@openai/codex/bin/codex\n"
                "  103 /usr/bin/vim notes-about-claude.md\n"
                "  104 codex exec --json run\n"
                "  105 /Applications/Claude.app/Contents/MacOS/Claude\n"
                "  106 bash -c echo claude\n")]
    (is (= [101 102 104] (mapv :pid (retire/agent-processes ps))))
    (is (str/starts-with? (:command (first (retire/agent-processes ps))) "/Users/p/.local/bin/claude"))))

(deftest a-project-s-worktrees-directory-is-read-as-the-session-launcher-reads-it
  (is (= "/c/Code/conversion-service-worktrees" (retire/worktrees-of "conversion-service" "/c/Code/document-service" nil)))
  (is (= "/c/Code/brian/.worktrees" (retire/worktrees-of "brian" "/c/Code/brian" ".worktrees")))
  (is (= "/abs/wt" (retire/worktrees-of "x" "/c/x" "/abs/wt"))))

(deftest code-must-name-every-checkout-its-worktrees-fukan-and-the-harness-source-a-clutch-needs
  (let [projects {"brian" {:directory "/c/brian" :worktrees "/c/brian/.worktrees"}
                  "conversion-service" {:directory "/c/document-service" :worktrees "/c/conversion-service-worktrees"}
                  "nido" {:directory "/c/nido" :worktrees "/c/nido-worktrees" :harness "brian"}}
        existing #{"/c/brian/.worktrees" "/c/conversion-service-worktrees" "/c/nido-worktrees"}
        all {"brian" "/c/brian" "document-service" "/c/document-service"
             "conversion-service-worktrees" "/c/conversion-service-worktrees"
             "nido" "/c/nido" "nido-worktrees" "/c/nido-worktrees" "fukan" "/c/fukan"}]
    (is (= [] (retire/code-gaps projects all existing)))
    (testing "a worktrees directory outside its checkout that exists is a session revive could not bring back"
      (is (= ["conversion-service's worktrees /c/conversion-service-worktrees"]
             (retire/code-gaps projects (dissoc all "conversion-service-worktrees") existing))))
    (testing "one that does not exist is no gap"
      (is (= [] (retire/code-gaps projects (dissoc all "conversion-service-worktrees") (disj existing "/c/conversion-service-worktrees")))))
    (testing "every clutch's design readings run fukan from the code volume — the devbox's brian, which has no canvas, too"
      (is (re-find #"^fukan" (first (retire/code-gaps projects (dissoc all "fukan") existing)))))
    (testing "nido's harness borrows from brian's checkout on the code volume (the mothership)"
      (is (re-find #"^brian \(a harness.edn" (first (retire/code-gaps (select-keys projects ["nido"]) (dissoc all "brian") existing)))))
    (testing "on another machine, where the recorded checkout is not, the one named as it is"
      (is (= [] (retire/code-gaps (select-keys projects ["nido"]) (assoc all "nido" "/home/p/Code/nido") (disj existing "/c/nido"))))
      (is (= ["nido's checkout /c/nido"]
             (retire/code-gaps (select-keys projects ["nido"]) (assoc all "nido" "/c/another") (conj existing "/c/nido")))
          "never in place of the one that is here"))
    (is (= ["nido's checkout /c/nido"] (retire/code-gaps (select-keys projects ["nido"]) (dissoc all "nido") existing)))))

(deftest default-worktrees-that-are-on-the-host-are-asked-for-though-no-session-is-recorded-in-them
  ;; only the host can see them: the import, which cannot, goes on without them
  (fs/with-temp-dir [d {}]
    (let [at    (fn [p] (str (fs/path d p)))
          ps    (into {} (for [p ["held" "empty" "absent"]]
                           [p {:directory (at p) :worktrees (retire/worktrees-of p (at p) nil)}]))
          code  (into {"fukan" (at "fukan")} (for [p (keys ps)] [p (at p)]))
          gaps  (fn [code] (retire/code-gaps ps code (#'retire/here ps)))]
      (doseq [p (keys ps)] (fs/create-dirs (at p)))
      (fs/create-dirs (fs/path d "held-worktrees" "wip"))
      (fs/create-dirs (fs/path d "empty-worktrees"))
      (is (= [(str "empty's worktrees " (at "empty-worktrees")) (str "held's worktrees " (at "held-worktrees"))] (gaps code)))
      (is (= [] (gaps (assoc code "held-worktrees" (at "held-worktrees") "empty-worktrees" (at "empty-worktrees"))))))))

(deftest only-an-agent-working-on-what-the-cutover-copies-holds-the-retire
  (let [as [{:pid 1 :cwd "/c/nido-worktrees/s1"} {:pid 2 :cwd "/c/other"} {:pid 3 :cwd nil}
            {:pid 4 :cwd "/h/.nido/homes/m/sessions/nido/s1"} {:pid 5 :cwd "/c/nido-worktrees-old"}]]
    (is (= [1 3 4] (mapv :pid (retire/agents-in as ["/h/.nido/homes/m" "/c/nido" "/c/nido-worktrees"]))))))

(deftest an-agent-descending-from-a-running-attempt-is-the-core-s-turn-never-the-person-s
  (let [pp (retire/parents "  1     0\n 6398     1\n80352  6398\n80355 80352\n80382 80355\n 7000     1\n 7001  7000\n")]
    (is (= {80382 80355 80355 80352 80352 6398} (select-keys pp [80382 80355 80352])))
    (is (= 80352 (retire/turn-of 80382 pp #{80352})) "a turn's agent: the Attempt's wrapper is its grandparent")
    (is (nil? (retire/turn-of 7001 pp #{80352})) "an agent the person started descends from no Attempt")
    (is (nil? (retire/turn-of 999 pp #{80352})) "a process the listing misses is the person's")))

(deftest the-preflight-refuses-what-it-could-not-measure-never-reads-it-as-fitting
  (is (= [] (retire/preflight-refusals [["home" 10] ["CODE x" 20]] 1000 [])))
  (is (re-find #"could not measure home" (first (retire/preflight-refusals [["home" nil] ["CODE x" 20]] 1000 [])))
      "an unmeasured home refuses, though the rest fits")
  (is (re-find #"could not read what is free" (first (retire/preflight-refusals [["home" 10]] nil []))))
  (is (re-find #"free .* more" (first (retire/preflight-refusals [["home" 1000]] 1000 []))) "a tenth more must be free")
  (is (= 2 (count (retire/preflight-refusals [["home" nil]] 1000 ["x"])))))

(deftest a-harness-source-is-named-from-the-runtime-s-path-and-a-host-checkout-s
  (is (= "brian" (retire/harness-source "/nido/code/brian/.claude")))
  (is (= "brian" (retire/harness-source "~/Code/brian/.claude")) "the host's ~/Code/nido still on the old main")
  (is (= "brian" (retire/harness-source (str (babashka.fs/home) "/Code/brian/.claude"))))
  (is (nil? (retire/harness-source "/elsewhere/brian/.claude")))
  (is (nil? (retire/harness-source nil))))

(deftest docker-s-data-root-is-read-in-its-own-units-and-an-unreadable-size-is-no-answer
  ;; round 6, decision 6: the bytes H2 copies onto the runtime's data root are a row of the
  ;; preflight; a size it cannot read refuses, never reads as nothing to copy
  (is (= (+ 30740000000 8487000 4313000000 0)
         (retire/docker-df-bytes "Images\t30.74GB\nContainers\t8.487MB\nLocal Volumes\t4.313GB\nBuild Cache\t0B\n")))
  (is (= 1200 (retire/docker-df-bytes "Images\t1.2kB")))
  (is (nil? (retire/docker-df-bytes "Images\tN/A")) "a size Docker did not write")
  (is (nil? (retire/docker-df-bytes "Images\t3GB\nContainers\t")) "one line unread spoils the sum")
  (is (nil? (retire/docker-df-bytes "")) "nothing read is no answer"))

(deftest on-the-containerd-store-the-preflight-counts-only-what-h2-copies
  ;; round 7, cutover I1: H2 copies /var/lib/docker; on the containerd image store images and
  ;; BuildKit's cache stay in containerd's own root on /, so they are not what must fit on the XFS
  ;; volume — only volumes and containers are
  (let [df "Images\t123.5GB\nContainers\t3.404MB\nLocal Volumes\t40.84GB\nBuild Cache\t100.9GB\n"]
    (is (= (+ 3404000 40840000000) (retire/docker-df-bytes df true)))
    (is (= (+ 123500000000 3404000 40840000000 100900000000) (retire/docker-df-bytes df false))
        "on the classic store everything Docker lists is under its data root")
    (is (nil? (retire/docker-df-bytes "Images\t3GB\nContainers\t1MB\n" true))
        "a counted row missing is no answer, never a smaller sum")
    (is (nil? (retire/docker-df-bytes "Images\t3GB\nContainers\t1MB\nLocal Volumes\tN/A\n" true))))
  (is (true? (retire/containerd-store? "[[\"driver-type\",\"io.containerd.snapshotter.v1\"]]")))
  (is (false? (retire/containerd-store? "[[\"Backing Filesystem\",\"extfs\"]]")))
  (is (false? (retire/containerd-store? nil)) "unknown counts every row: too much, never too little"))

(deftest off-a-mac-the-preflight-measures-the-data-root-named-never-the-one-being-left
  (with-redefs [retire/mac? (constantly false)]
    (let [[free where row] (#'retire/free-for-runtime nil)]
      (is (nil? free) "no :data-root named: nothing is known to fit")
      (is (str/includes? where ":data-root"))
      (is (nil? row)))
    (let [d (str (fs/create-temp-dir))
          target (str d "/docker")]
      (with-redefs [retire/run (fn [& argv]
                                 (cond (= ["docker" "info" "-f" "{{.DockerRootDir}}"] argv) {:exit 0 :out "/var/lib/docker\n"}
                                       (= ["docker" "system" "df" "--format" "{{.Type}}\t{{.Size}}"] (vec argv)) {:exit 0 :out "Images\t2GB\n"}
                                       (= "df" (first argv))
                                       {:exit 0 :out (if (= "/var/lib/docker" (last argv))
                                                       "F 1K-blocks Used Available Capacity Mounted\n/dev/root 100 1 2500000000 1% /\n"
                                                       "F 1K-blocks Used Available Capacity Mounted\n/dev/xfs 100 1 348000000 1% /home/x/.nido\n")}
                                       :else {:exit 1 :out ""}))]
        (let [[free where [what bytes]] (#'retire/free-for-runtime target)]
          (is (= (* 348000000 1024) free) "the target's filesystem, not the 2.5T root being left")
          (is (str/includes? where "measured at") "the target does not exist yet: its nearest directory")
          (is (str/includes? what "which H2 moves onto"))
          (is (= 2000000000 bytes) "what H2 copies there is counted"))))))

(deftest a-claude-code-spare-waiting-in-its-daemon-s-directory-holds-no-retire
  ;; r6-cutover (carried round-5 N4): a spare (claude bg-spare / bg-pty-host) waits in the daemon's
  ;; spare directory under /tmp, not under any root the cutover copies; claimed, it is an agent
  (let [roots ["/Users/u/.nido/homes/mothership" "/Users/u/Code/nido"]
        spare {:pid 1 :command "claude bg-spare --bg-spare /tmp/cc-daemon-501/d7/spare/e7.claim.sock"
               :cwd "/private/tmp/cc-daemon-501/d7ec80fa/spare"}
        claimed (assoc spare :pid 2 :cwd "/Users/u/Code/nido")]
    (is (= [claimed] (retire/agents-in [spare claimed] roots)))))

(deftest the-name-commits-are-made-under-is-read-from-jj-else-git
  (let [host (fn [answers] (with-redefs [retire/run (fn [& argv] (let [v (get answers [(first argv) (last argv)])]
                                                                   {:exit (if v 0 1) :out (str v "\n") :err ""}))]
                             (:who (#'retire/host-identity))))]
    (is (= "Ada <a@x>" (host {["jj" "user.name"] "Ada" ["jj" "user.email"] "a@x"
                              ["git" "user.name"] "Eve" ["git" "user.email"] "e@x"})))
    (is (= "Eve <e@x>" (host {["jj" "user.name"] "Ada" ["git" "user.name"] "Eve" ["git" "user.email"] "e@x"}))
        "never half of one and half of the other")
    (is (nil? (host {["git" "user.name"] "Eve"})))))

(deftest a-service-the-supervisor-still-holds-is-never-read-as-absent
  (let [home (str (fs/create-temp-dir))
        mac? (str/includes? (str/lower-case (System/getProperty "os.name")) "mac")
        unit (first (retire/unit-names "nido-build-none"))
        ask  (fn [answers]
               (with-redefs-fn {#'retire/run (fn [& argv]
                                               (or (some (fn [[k r]] (when (some #{k} argv) (merge {:exit 0 :out "" :err ""} r))) answers)
                                                   {:exit 0 :out "501\n" :err ""}))
                                #'retire/let-go? (fn [u] (let [h (#'retire/held? u)] (if (false? h) true (str "held: " h))))}
                 #(#'retire/retire-unit! unit false)))]
    (try
      (testing "its file is gone — an earlier retire moved it — and the supervisor still holds it"
        (is (= :failed (:did (ask (if mac?
                                    {"print" {:exit 0} "bootout" {:exit 5 :err "Input/output error"}}
                                    {"show" {:out "LoadState=not-found\nActiveState=active\n"}
                                     "disable" {:exit 1} "stop" {:exit 1} "is-active" {:out "active\n"}}))))))
      (testing "a supervisor that cannot be asked says nothing of the service"
        (let [r (ask (if mac? {"print" {:exit 125 :err "Domain does not support specified action"}}
                         {"show" {:exit 1 :err "Failed to connect to bus"}}))]
          (is (= :failed (:did r)))
          (is (re-find #"Domain does not|Failed to connect" (str (:why r))))))
      (testing "one it does not hold, with no file, is absent"
        (is (= :absent (:did (ask (if mac? {"print" {:exit 113}}
                                      {"show" {:out "LoadState=not-found\nActiveState=inactive\n"}}))))))
      (finally (fs/delete-tree home)))))

(deftest a-host-whose-processes-cannot-be-listed-is-not-one-where-no-agent-runs
  (let [home (str (fs/create-temp-dir))]
    (try
      (with-redefs-fn {#'retire/run (fn [& _] {:exit 1 :out "" :err "ps: operation not permitted"})}
        #(is (thrown-with-msg? clojure.lang.ExceptionInfo #"could not be listed.*operation not permitted"
                               (#'retire/agents-and-turns home))))
      (finally (fs/delete-tree home)))))

(deftest a-pid-the-host-gave-to-another-process-is-not-the-one-recorded
  (let [roots ["/h/.nido/homes/m" "/c/nido" "/c/nido-worktrees"]
        t     1766800000000
        entry {:file "state/sessions.edn" :at t :dirs #{"/c/nido-worktrees/s1"} :instance-id "nido--s1"}
        of    (fn [proc & records] (retire/standing-of (merge {:started (- t 5000) :args "java -jar x" :cwd "/"} proc) records roots))]
    (is (= :recorded (of {:cwd "/c/nido-worktrees/s1"} entry)))
    (is (= :recorded (of {:args "postgres -D /h/.nido/homes/m/shared/brian/pg-data"} {:file "shared/brian/pg-data/postmaster.pid" :at t})))
    (is (= :recorded (of {:args "front --instance nido--s1"} entry)) "by its session's instance")
    (is (= :recorded (of {:args "front nido--s2"} {:file "state/nido--s2/repl-front.pid" :at t})) "which a pid file's own directory names too")
    (testing "started after the entry was written, though before its file was, and naming nothing of the clutch: another's"
      (is (= :other (of {:started (+ t 60000) :args "/Applications/Mail.app" :cwd "/"} entry))))
    (testing "in doubt"
      (is (= :doubt (of {:args "vim notes" :cwd "/Users/p"} entry)) "old enough, and nothing names the clutch")
      (is (= :doubt (of {:args "sleep 9"} {:file "state/nido--s1/repl-front.pid" :at t})) "a pid file's time shows nothing of what the process is")
      (is (= :doubt (of {:cwd "/c/nido-worktrees/s1"} (dissoc entry :at))) "it names the session, and the entry does not say when it was written")
      (is (= :doubt (of {:started (+ t 60000) :cwd "/c/nido-worktrees/s1"} entry)) "it names the session, and is younger than the entry")
      (is (= :doubt (of {:started nil :cwd "/c/nido-worktrees/s1"} entry)) "the host does not say when it started")
      (is (= :doubt (of {:args nil :cwd nil} entry)))
      (doseq [unread [{:args nil} {:cwd nil} {:args nil :cwd nil}]]
        (is (= :doubt (of (merge {:started (+ t 60000)} unread) entry))
            "younger than the entry, and what the host did not say of it may name the clutch"))
      (is (= :doubt (of {:cwd "/c/nido-old"} entry)) "a sibling's directory is not the clutch's")
      (is (= :doubt (of {:args "x nido--s10"} entry)) "nor another instance's name"))
    (is (= :recorded (of {:started (+ t 60000) :cwd "/c/nido-worktrees/s1"} entry {:file "state/nido--s1/repl.pid" :at (+ t 90000)}))
        "a REPL started again on demand: its own pid file, written since, shows it")))

(deftest the-retire-never-signals-a-process-that-only-reuses-a-recorded-pid
  (let [home  (str (fs/create-temp-dir)) away (str (fs/create-temp-dir))
        other (spawn! [] away) unsure (spawn! [] away) repl (spawn! [] home)
        entry (fn [p ago] {:repl-pid (.pid p) :project-dir "/w/s" :instance-id "p--s" :created-at (str (.minusSeconds (java.time.Instant/now) ago))})]
    (try
      (fs/create-dirs (fs/path home "state" "p--s3"))
      ;; one file, written now for a session of now: its time says nothing of the older entry
      (spit (str (fs/path home "state" "sessions.edn"))
            (pr-str {"/w/s1" (entry other 86400) "/w/s2" (entry repl 0)}))
      (spit (str (fs/path home "state" "p--s3" "repl-front.pid")) (str (.pid unsure)))
      (let [ps (retire/host-processes home)]
        (is (= {(.pid repl) :recorded (.pid unsure) :doubt} (into {} (map (juxt :pid :standing)) ps))
            "the other's process is not named; the one in doubt is, as in doubt"))
      (testing "what it runs could not be read, whatever ps printed before it failed"
        (let [run @#'retire/run]
          (doseq [failed [{:exit 124 :out "" :err "ps did not end within 60000 ms"} {:exit 1 :out "sleep 9\n" :err ""}]]
            (with-redefs-fn {#'retire/run (fn [& argv] (if (= "ps" (first argv)) failed (apply run argv)))}
              #(let [p (first (filter (comp #{(.pid other)} :pid) (retire/host-processes home)))]
                 (is (= :doubt (:standing p)) "it is named, in doubt")
                 (is (str/includes? (#'retire/doubt-line p) "it runs a command line that could not be read in ")))))))
      (testing "one that ended while the retire looked, its pid another's now, is sent nothing"
        (let [sent (atom [])]
          (binding [retire/*grace-ms* {:term 300 :fast 300}]
            (with-redefs-fn {#'retire/run (fn [& argv] (swap! sent conj argv) {:exit 0 :out "" :err ""})}
              #(is (= [] (vec (retire/end-processes! [{:pid (.pid other) :files ["x"] :started 1}]))))))
          (is (= [] @sent))
          (is (.isAlive other))))
      (finally (run! #(.destroy %) [other unsure repl]) (fs/delete-tree home) (fs/delete-tree away)))))

(deftest a-recorded-pid-whose-process-is-younger-than-its-record-is-judged-never-passed-over
  (let [home (str (fs/create-temp-dir)) away (str (fs/create-temp-dir))
        [repl turn preview other] (map #(spawn! [] %) [home home away away])
        rec! (fn [rel text]
               (let [f (fs/path home rel)]
                 (fs/create-dirs (fs/parent f))
                 (spit (str f) text)
                 (fs/set-last-modified-time f (- (System/currentTimeMillis) 3600000))))]
    (try
      (rec! "state/p--s1/repl.pid" (str (.pid repl)))
      (rec! "launch/jobs/j1/attempt-1/pid" (str (.pid turn)))
      (rec! "state/p--s2/preview.edn" (pr-str {:pid (.pid preview)}))
      (rec! "state/p--s3/repl.pid" (str (.pid other)))
      (is (= {(.pid repl) :doubt (.pid turn) :doubt}
             (into {} (map (juxt :pid :standing)) (retire/host-processes home)))
          "each that runs in the home is named in doubt, an Attempt's too; what names nothing of the clutch is another's")
      (is (= [] (retire/host-turns home)) "the Attempt is not awaited for a process it never was")
      (is (= [] (#'clutch-task/running-in home [home])) "an export is not refused for a pid the host gave out again")
      (finally (run! #(.destroy %) [repl turn preview other]) (fs/delete-tree home) (fs/delete-tree away)))))

(deftest a-host-that-does-not-list-its-processes-has-not-said-that-none-runs
  (let [home (str (fs/create-temp-dir)) p (spawn! [] home) sh launch/sh!]
    (try
      (fs/create-dirs (fs/path home "state/p--s1"))
      (spit (str (fs/path home "state/p--s1/repl.pid")) (str (.pid p)))
      (is (= [(.pid p)] (map :pid (retire/host-processes home))))
      (doseq [answer [{:exit 124 :out "" :err "ps did not end within 60000 ms" :timed-out true}
                      {:exit 0 :out "" :err ""}
                      {:exit 1 :out "    1     0\n" :err ""}
                      ;; one that lists only a part of them
                      {:exit 0 :out "    1     0\n" :err ""}]]
        (with-redefs [launch/sh! (fn [opts & argv] (if (= "ps" (first (flatten argv))) answer (apply sh opts argv)))]
          (doseq [ask [#(retire/host-processes home) #(#'clutch-task/running-in home [home])]]
            (is (thrown-with-msg? clojure.lang.ExceptionInfo #"processes could not be listed" (ask)) (pr-str answer)))))
      (finally (.destroy p) (fs/delete-tree home)))))

(deftest a-process-that-ended-before-it-was-judged-is-named-by-nobody
  (let [home (str (fs/create-temp-dir)) away (str (fs/create-temp-dir))
        [repl turn stays] (map #(spawn! [] %) [home home home])
        rec! (fn [rel p] (let [f (fs/path home rel)] (fs/create-dirs (fs/parent f)) (spit (str f) (str (.pid p)))))
        end! (fn [p] (.destroyForcibly p) (.waitFor p))]
    (try
      (rec! "state/p--s1/repl.pid" repl)
      (rec! "state/p--s2/repl.pid" stays)
      (rec! "launch/jobs/j1/attempt-1/pid" turn)
      (let [scan clutch-task/recorded-processes turns retire/host-turns]
        (with-redefs [clutch-task/recorded-processes (fn [& a] (let [r (apply scan a)] (end! repl) r))
                      retire/host-turns (fn [h] (let [r (turns h)] (end! turn) r))]
          (with-redefs-fn {#'retire/running-agents (constantly []) #'retire/port-free? (constantly true)}
            #(is (= [(str (.pid stays))]
                    (map (fn [l] (second (re-find #"pid (\d+)" l))) (#'retire/runs-again home [] 1 (constantly false))))
                 "in the last look"))
          (is (= [(.pid stays)] (map :pid (retire/host-processes home))) "in the first")))
      (testing "an agent that ended since the listing holds nothing; one whose directory cannot be read does"
        (let [listed (fn [pid] (fn [& argv] {:exit 0 :err "" :out (if (some #{"pid=,args="} argv) (str pid " claude\n") "1 0\n")}))
              asked  (fn [pid] (with-redefs-fn {#'retire/run (listed pid) #'retire/cwd-of (constantly nil)} #(#'retire/running-agents home)))]
          (is (= [] (asked (.pid repl))))
          (is (= [(.pid stays)] (map :pid (asked (.pid stays)))))))
      (finally (run! end! [repl turn stays]) (fs/delete-tree home) (fs/delete-tree away)))))

(deftest finished-attempts-whose-pids-the-host-gave-out-again-cost-one-listing-and-name-no-one
  (let [home (str (fs/create-temp-dir)) away (str (fs/create-temp-dir)) other (spawn! [] away) sh launch/sh!
        asked (atom 0) old (- (System/currentTimeMillis) (* 90 86400000))]
    (try
      (doseq [[i pid] (map-indexed vector (concat [(.pid other)] (range 5000000 5001500)))]
        (let [d (fs/path home "launch/jobs" (str "j" i) "attempt-1")]
          (fs/create-dirs d)
          (spit (str (fs/path d "pid")) (str pid))
          (spit (str (fs/path d "exit")) "0")
          (fs/set-last-modified-time (fs/path d "pid") old)))
      (with-redefs [launch/sh! (fn [opts & argv] (swap! asked inc) (apply sh opts argv))]
        (is (= [(.pid other)] (map :pid (clutch-task/recorded-processes home [home]))))
        (is (= 1 @asked) "one listing, however many records"))
      (is (= [] (retire/host-processes home)))
      (is (= [] (#'clutch-task/running-in home [home])))
      (finally (.destroy other) (fs/delete-tree home) (fs/delete-tree away)))))

(deftest what-an-older-record-says-of-a-pid-ends-no-attempt-and-makes-no-postmaster
  (let [attempt {:file "launch/jobs/j1/attempt-1/pid" :pid 4}]
    (is (= [] (retire/to-end [attempt {:file "state/sessions.edn" :pid 4} {:file "state/p--s/repl.pid" :pid 4 :younger? true}]))
        "an Attempt still awaited, whatever else names its pid")
    (is (= [4] (map :pid (retire/to-end [(assoc attempt :younger? true)]))) "one its record cannot name is judged like any other")
    (is (= [false] (map :postmaster? (retire/to-end [{:file "state/p--s/repl.pid" :pid 5}
                                                     {:file "shared/p/pg-data/postmaster.pid" :pid 5 :younger? true}]))))))

(deftest a-unit-a-login-would-start-again-is-not-retired
  (let [retire (fn [answers]
                 (with-redefs-fn {#'retire/run (fn [& argv]
                                                 (merge {:exit 0 :out "" :err ""}
                                                        (some (fn [[k r]] (when (some #{k} argv) r)) answers)))}
                   #(#'retire/retire-unit! "nido-x-core.service" false)))
        held {"show" {:out "LoadState=loaded\nActiveState=active\n"}}]
    (is (= :disabled (:did (retire (merge held {"is-active" {:exit 3 :out "inactive\n"} "is-enabled" {:exit 1 :out "disabled\n"}})))))
    (testing "disable failed and the unit's file is there: failed, though the stop took"
      (let [r (retire (merge held {"disable" {:exit 1 :err "Failed to disable unit: Read-only file system"}
                                   "is-active" {:exit 3 :out "inactive\n"} "is-enabled" {:out "enabled\n"}}))]
        (is (= :failed (:did r)))
        (is (re-find #"Read-only file system" (:why r)))
        (is (re-find #"enabled" (:why r)))))
    (is (= :failed (:did (retire (merge held {"disable" {:exit 1 :err "x"} "is-active" {:out "inactive\n"} "is-enabled" {:exit 1 :out "disabled\n"}})))))
    (is (= :failed (:did (retire (merge held {"is-active" {:out "inactive\n"} "is-enabled" {:out "enabled\n"}}))))
        "disable said it did, and a login would start it")
    (is (= :failed (:did (retire (merge held {"is-active" {:out "inactive\n"} "is-enabled" {:exit 1 :err "Failed to connect to bus"}}))))
        "one that cannot be asked of")
    (testing "the bus's own missing file says nothing of the unit's"
      (is (= :failed (:did (retire (merge held {"is-active" {:exit 3 :out "inactive\n"}
                                                "is-enabled" {:exit 1 :err "Failed to connect to bus: No such file or directory"}}))))))
    (testing "its file is gone and it still ran: stopped, nothing left to start it"
      (is (= :disabled (:did (retire (merge held {"disable" {:exit 1 :err "Unit file nido-x-core.service does not exist."}
                                                  "is-active" {:exit 3 :out "inactive\n"}
                                                  "is-enabled" {:exit 1 :err "Failed to get unit file state for nido-x-core.service: No such file or directory"}}))))))))

(deftest a-credential-the-host-prints-is-carried-as-it-is-kept
  (let [printed #'retire/printed]
    (is (= " a b " (printed {:exit 0 :out " a b \n"})) "less the line's own newline alone")
    (is (= "k\n" (printed {:exit 0 :out "k\n\n"})))
    (is (nil? (printed {:exit 0 :out "\n"})))
    (is (nil? (printed {:exit 1 :out "x\n"})))))

(deftest what-the-last-look-finds-running-is-named-with-the-command-that-ends-it
  (let [home  (str (fs/create-temp-dir))
        front (spawn! [] home) pm (spawn! [] home) turn (spawn! [] home)
        rec!  (fn [rel p] (let [f (fs/path home rel)] (fs/create-dirs (fs/parent f)) (spit (str f) (str (.pid p) "\n"))))]
    (try
      (rec! "state/p--s1/repl-front.pid" front)
      (rec! "shared/p/pg-data/postmaster.pid" pm)
      (rec! "launch/jobs/j1/attempt-1/pid" turn)
      (with-redefs-fn {#'retire/running-agents (constantly []) #'retire/port-free? (constantly true)}
        #(let [lines (#'retire/runs-again home [] 1 (constantly false))]
           (is (= 3 (count lines)) (pr-str lines))
           (doseq [[p sig] [[front "TERM"] [pm "INT"] [turn "TERM"]]]
             (is (some (fn [l] (and (str/includes? l (str "STILL RUNNING · ")) (str/ends-with? l (str "end it: kill -" sig " " (.pid p))))) lines)
                 (pr-str lines)))))
      (finally (run! #(.destroy %) [front pm turn]) (fs/delete-tree home)))))

(defn- retire-in-a-child
  "The whole verb over the home of clutch nido-build-none in machine directory `m`, in a process of its
   own, which it exits: a supervisor that holds nothing at the first look at each service, and where
   `back?` runs each again after it."
  [m mac? back? & args]
  (let [form `(do (require '~'tasks.nido-retire)
                  (let [asked# (atom 0)]
                    (with-redefs-fn
                      {(resolve 'tasks.nido-retire/mac?) (constantly ~mac?)
                       (resolve 'tasks.nido-retire/port-free?) (constantly true)
                       (resolve 'tasks.nido-retire/run)
                       (fn [& argv#]
                         (let [has# (fn [w#] (some (fn [a#] (= w# a#)) argv#))
                               again# (fn [] (and ~back? (< 3 (swap! asked# inc))))]
                           (merge {:exit 0 :out "501\n" :err ""}
                                  (cond (has# "print") {:exit (if (again#) 0 113)}
                                        (has# "show") {:out "LoadState=not-found\nActiveState=inactive\n"}
                                        (has# "is-active") {:out (if ~back? "active\n" "inactive\n")}
                                        (has# "is-enabled") {:exit 1 :out "not-found\n"}
                                        (has# "pid=,args=") {:out "1 init\n"}
                                        (has# "pid=,ppid=") {:out "1 0\n"}))))}
                      (fn [] ((resolve 'tasks.nido-retire/retire-host-cmd) ":clutch" "nido-build-none" ":machine" ~m ~@args)))))]
    (babashka.process/sh {:dir (System/getProperty "user.dir")} "bb" "--config" "bb.edn" "-e" (pr-str form))))

(deftest a-service-started-again-while-the-retire-waited-is-not-recorded-as-retired
  (doseq [mac? [true false] back? [true false]]
    (let [m    (str (fs/create-temp-dir))
          home (fs/path m "homes" "nido-build-none")]
      (try
        (fs/create-dirs home)
        (let [{:keys [exit out err]} (retire-in-a-child m mac? back?)]
          (is (= (if back? 1 0) exit) (str out err))
          (is (= (not back?) (fs/exists? (fs/path home retire/retired-file))))
          (is (= back? (boolean (re-find #"STILL LOADED · \S*nido-build-none" out))) out))
        (finally (fs/delete-tree m))))))

(deftest an-attempt-left-by-the-person-s-word-is-named-and-kept-in-the-record
  (let [m    (str (fs/create-temp-dir))
        home (fs/path m "homes" "nido-build-none")
        rec  "launch/jobs/j1/attempt-1/pid"
        p    (spawn! [] m)]
    (try
      (fs/create-dirs (fs/parent (fs/path home rec)))
      (spit (str (fs/path home rec)) (str (.pid p)))
      (let [{:keys [exit out err]} (retire-in-a-child m true false ":wait" "0" ":leave" (str "[" (.pid p) "]"))]
        (is (= 0 exit) (str out err))
        (is (str/includes? out (str "left, not the clutch's by your word · pid " (.pid p) " · " rec)) out)
        (is (= [{:pid (.pid p) :files [rec]}]
               (map #(select-keys % [:pid :files]) (:left (clojure.edn/read-string (slurp (str (fs/path home retire/retired-file)))))))))
      (is (.isAlive p))
      (finally (.destroy p) (fs/delete-tree m)))))
