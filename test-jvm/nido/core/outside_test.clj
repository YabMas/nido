(ns nido.core.outside-test
  "The outside stratum: the job runner against a fake executor whose runs are shell scripts, the
   Claude adapter's parsing and hook, the ask tool, and reconcile's observations and calls."
  (:require [clojure.data.json :as json]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [nido.core.ask-tool :as ask-tool]
            [nido.core.domain :as d]
            [nido.core.reconcile :as rec]
            [nido.core.store :as store]
            [nido.core.turn :as turn]
            [nido.core.writer :as writer]
            [nido.executor.claude :as claude]
            [nido.platform.clutch :as clutch]
            [nido.platform.process :as proc]
            [nido.test.sessions :as sessions])
  (:import [java.lang ProcessHandle]
           [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]))

(defn- temp-dir [] (str (Files/createTempDirectory "nido-outside-" (make-array FileAttribute 0))))

(def ^:private admission-root
  "The admission records this namespace's runs wait on: a directory of its own, in the temp dir —
   under bb nido:test, inside the run's home — so a run of the host's, or of another of the suite's
   children, never holds one of these back."
  (temp-dir))

(def fake
  "An executor whose run is `sh -c` of the spec's instructions on the first run, and of
   :on-resume (given the resolution in $RESOLUTION) on later ones. Its outcome is the last line of
   output read as EDN, or nil when that is not an EDN map. Its run's admission wrapper reads the
   namespace's own records (`admission-root`)."
  {:launch  (fn [{:keys [run spec resolution]}]
              {:argv ["sh" "-c" (if (= 1 run) (:instructions spec) (:on-resume spec))]
               :env  {"RESOLUTION" (pr-str resolution) "NIDO_ADMISSION_ROOT" admission-root}})
   :outcome (fn [rdir]
              (let [f (io/file rdir "out")]
                (when (.exists f)
                  (let [x (try (edn/read-string (last (str/split-lines (slurp f)))) (catch Exception _ nil))]
                    (when (map? x) x)))))})

(defn- await-until [f ms]
  (let [end (+ (System/currentTimeMillis) ms)]
    (loop [] (or (f) (when (< (System/currentTimeMillis) end) (Thread/sleep 25) (recur))))))

(defmacro with-core
  "`binding` destructures {:s store :w writer :runner :root :cmd!}: a writer publishing to a runner
   over `root`, and `cmd!` to submit a command to a workstream and await its outcome."
  [[binding opts] & body]
  `(let [dir# (temp-dir)
         root# (str dir# "/turns")
         s# (store/open (str dir# "/core.db"))
         runner-ref# (atom nil)
         w# (writer/start s# {:publish #(turn/changed! @runner-ref# %)})
         runner# (reset! runner-ref# (turn/start (merge {:root root# :executors {:fake fake}
                                                         :submit #(writer/submit! w# %)}
                                                        ~opts)))
         n# (atom 0)
         ~binding {:s s# :w w# :runner runner# :root root#
                   :cmd! (fn [ws# c#] (deref (writer/submit! w# {:key (str "test-" (swap! n# inc)) :ws ws# :command c#})
                                             10000 nil))}]
     (try ~@body
          (finally (turn/stop! runner#) (writer/stop! w#) (store/close s#)))))

(defn- turn-of [s ws t] (get-in (store/state s ws) [:jobs t]))

(defn- spec [instructions & {:as more}] (merge {:executor :fake :instructions instructions} more))

(deftest a-turn-runs-after-its-commit-and-its-outcome-is-recorded
  (with-core [{:keys [s cmd!]} {}]
    (doseq [c (sessions/ready {:command :open-unit :unit "u" :project "p" :goal "g"} "/tmp")] (cmd! "ws" c))
    (cmd! "ws" {:command :start-job :job "t" :unit "u" :spec (spec "echo '{:outcome :completed :detail {:summary \"done\"}}'")})
    (is (await-until #(= :completed (:status (turn-of s "ws" "t"))) 10000))
    (is (= {:summary "done"} (:detail (turn-of s "ws" "t"))))
    (is (= {:events [{:event :job-ended :job "t" :outcome :completed :detail {:summary "done"}}]}
           (update-in (store/command-outcome s "outcome/ws/t/1") [:events 0] dissoc :at))
        "the outcome is a command keyed by its run")
    (is (= :succeeded (get-in (turn-of s "ws" "t") [:machine :state]))
        "and the Job's machine, admitted in the commit that opened it, ends it succeeded")))

(deftest a-spec-that-names-no-executor-runs-on-the-runners-default
  (with-core [{:keys [s cmd!]} {:default-executor :fake}]
    (doseq [c (sessions/ready {:command :open-unit :unit "u" :project "p" :goal "g"} "/tmp")] (cmd! "ws" c))
    (cmd! "ws" {:command :start-job :job "t" :unit "u"
                :spec {:instructions "echo '{:outcome :completed :detail {:summary \"default\"}}'"}})
    (is (await-until #(= :completed (:status (turn-of s "ws" "t"))) 10000))
    (is (= {:summary "default"} (:detail (turn-of s "ws" "t"))))))

(def ^:private starved
  "An executor whose runs the memory gate can never admit: their launch declares a headroom no host
   has, so the wrapper waits."
  (assoc fake :launch (fn [ctx] (update ((:launch fake) ctx)
                                       :env assoc "NIDO_ADMISSION_HEADROOM_BYTES" "1000000000000000"))))

(deftest a-run-waits-for-memory-inside-itself-and-reads-waiting
  (testing "admitted: the agent runs under its lease"
    (with-core [{:keys [s cmd!]} {}]
      (doseq [c (sessions/ready {:command :open-unit :unit "u" :project "p" :goal "g"} "/tmp")] (cmd! "ws" c))
      (cmd! "ws" {:command :start-job :job "t" :unit "u"
                  :spec (spec "test -n \"$NIDO_ADMISSION_LEASE\" && echo '{:outcome :completed}'")})
      (is (await-until #(= :completed (:status (turn-of s "ws" "t"))) 20000))))
  (testing "held back: launched at once, read as waiting for memory, and ended like any run"
    (with-core [{:keys [s cmd! root]} {:executors {:fake starved}}]
      (doseq [c (sessions/ready {:command :open-unit :unit "u" :project "p" :goal "g"} "/tmp")] (cmd! "ws" c))
      (cmd! "ws" {:command :start-job :job "t" :unit "u" :spec (spec "echo '{:outcome :completed}'")})
      (is (await-until #(.exists (io/file (turn/run-dir (turn/turn-dir root "ws" "t") 1) "pid")) 10000)
          "its directory, lock and pid exist: the runner launched it")
      (is (await-until #(= :waiting-memory (:kind (d/activity (store/state s "ws")))) 15000)
          "the core reads it waiting, not working")
      (cmd! "ws" {:command :hold-unit :unit "u"})
      (is (await-until #(= :cancelled (:status (turn-of s "ws" "t"))) 15000)))))

(deftest a-run-acts-for-the-clutch-of-the-core-that-starts-it
  ;; A core that resolved its clutch from its cwd, inside the home, starts a run in a worktree
  ;; outside it: the run is handed the clutch, or a nido verb under it would resolve none.
  (with-redefs [clutch/child-env (fn [& _] {"NIDO_HOME" "/nowhere-m" "NIDO_MACHINE" "/nowhere"})]
    (with-core [{:keys [s cmd!]} {}]
      (doseq [c (sessions/ready {:command :open-unit :unit "u" :project "p" :goal "g"} "/tmp")] (cmd! "ws" c))
      (cmd! "ws" {:command :start-job :job "t" :unit "u"
                  :spec (spec "echo \"{:outcome :completed :detail {:home \\\"$NIDO_HOME\\\" :machine \\\"$NIDO_MACHINE\\\"}}\""
                              :cwd "/tmp")})
      (is (await-until #(= :completed (:status (turn-of s "ws" "t"))) 10000))
      (is (= {:home "/nowhere-m" :machine "/nowhere"} (:detail (turn-of s "ws" "t")))))))

(deftest an-asked-turn-ends-and-resumes-with-its-resolution
  (with-core [{:keys [s cmd! root]} {}]
    (doseq [c (sessions/ready {:command :open-unit :unit "u" :project "p" :goal "g"} "/tmp")] (cmd! "ws" c))
    (cmd! "ws" {:command :start-job :job "t" :unit "u"
                :spec (spec "echo '{:outcome :asked :call {:id \"c1\" :question \"which?\"}}'"
                            :on-resume "echo \"{:outcome :completed :detail {:resumed-with $RESOLUTION}}\"")})
    (is (await-until #(= :asked (:status (turn-of s "ws" "t"))) 10000))
    (is (= "which?" (get-in (turn-of s "ws" "t") [:call :question])))
    (cmd! "ws" {:command :answer-call :job "t" :answer "this"})
    (Thread/sleep 300)
    (is (not (.exists (io/file (turn/run-dir (turn/turn-dir root "ws" "t") 2))))
        "a resolution alone starts nothing: no process runs the job until it is resumed")
    (cmd! "ws" {:command :resume-job :job "t"})
    (is (await-until #(= :completed (:status (turn-of s "ws" "t"))) 10000))
    (is (= {:resumed-with {:answered "this"}} (:detail (turn-of s "ws" "t"))))))

(deftest output-that-is-no-outcome-fails-the-turn-and-leaves-its-actions-unknown
  (with-core [{:keys [s cmd!]} {}]
    (doseq [c (sessions/ready {:command :open-unit :unit "u" :project "p" :goal "g"} "/tmp")] (cmd! "ws" c))
    (cmd! "ws" {:command :start-job :job "t" :unit "u" :spec (spec "echo 'I did some things'")})
    (is (await-until #(= :failed (:status (turn-of s "ws" "t"))) 10000))
    (is (= #{(d/attempt-unknown-key "t" 1)} (get-in (store/state s "ws") [:units "u" :unknowns])))
    (testing "and a report that is not one of the four outcomes is failed"
      (is (= :failed (:outcome (turn/parse-outcome {:outcome :finished}))))
      (is (= :failed (:outcome (turn/parse-outcome {:outcome :asked}))) "an ask without its call")
      (is (= :failed (:outcome (turn/parse-outcome "text")))))))

(deftest a-run-that-dies-says-why-on-the-turn
  (with-core [{:keys [s cmd!]} {}]
    (doseq [c (sessions/ready {:command :open-unit :unit "u" :project "p" :goal "g"} "/tmp")] (cmd! "ws" c))
    (cmd! "ws" {:command :start-job :job "t" :unit "u"
                :spec (spec "echo 'starting' >&2; echo 'oh no: Bun has crashed.' >&2; exit 134")})
    (is (await-until #(= :failed (:status (turn-of s "ws" "t"))) 10000))
    (is (= {:reason :ended-without-outcome :stderr "starting\noh no: Bun has crashed."}
           (:detail (turn-of s "ws" "t")))
        "the last its run wrote to stderr is kept beside the reason"))
  (testing "a run that wrote nothing there keeps the reason alone"
    (let [d (temp-dir)]
      (is (nil? (turn/stderr-tail d)))
      (spit (io/file d "err") (str/join "\n" (map #(str "line " %) (range 40))))
      (is (= 12 (count (str/split-lines (turn/stderr-tail d)))) "and a long one keeps its last lines"))))

(deftest a-run-past-its-deadline-is-cancelled
  (with-core [{:keys [s cmd!]} {}]
    (doseq [c (sessions/ready {:command :open-unit :unit "u" :project "p" :goal "g"} "/tmp")] (cmd! "ws" c))
    (cmd! "ws" {:command :start-job :job "t" :unit "u" :spec (spec "sleep 30" :deadline-ms 300)})
    (is (await-until #(= :cancelled (:status (turn-of s "ws" "t"))) 10000))
    (is (= {:reason :deadline} (:detail (turn-of s "ws" "t"))))))

(deftest a-run-is-told-when-its-deadline-ends-it
  (with-core [{:keys [s cmd!]} {}]
    (doseq [c (sessions/ready {:command :open-unit :unit "u" :project "p" :goal "g"} "/tmp")] (cmd! "ws" c))
    (let [before (System/currentTimeMillis)]
      (cmd! "ws" {:command :start-job :job "t" :unit "u"
                  :spec (spec "echo \"{:outcome :completed :detail {:deadline $NIDO_CORE_DEADLINE}}\""
                              :deadline-ms 60000)})
      (is (await-until #(= :completed (:status (turn-of s "ws" "t"))) 10000))
      (is (<= (+ before 60000) (:deadline (:detail (turn-of s "ws" "t"))) (+ (System/currentTimeMillis) 60000))
          "the epoch millisecond its deadline falls at: its launch plus the spec's :deadline-ms"))))

(deftest a-hold-cancels-the-run-only-after-its-commit
  (with-core [{:keys [s cmd! root]} {}]
    (doseq [c (sessions/ready {:command :open-unit :unit "u" :project "p" :goal "g"} "/tmp")] (cmd! "ws" c))
    (cmd! "ws" {:command :start-job :job "t" :unit "u" :spec (spec "sleep 30")})
    (let [pid-f (io/file (turn/run-dir (turn/turn-dir root "ws" "t") 1) "pid")]
      (is (await-until #(.exists pid-f) 10000))
      (let [ph (.get (ProcessHandle/of (parse-long (str/trim (slurp pid-f)))))]
        (is (.isAlive ph))
        (cmd! "ws" {:command :hold-unit :unit "u"})
        (is (await-until #(not (.isAlive ph)) 10000) "the run is cancelled through the port")
        (Thread/sleep 300)
        (is (= {:status :cancelled :ended-by :takeover}
               (select-keys (turn-of s "ws" "t") [:status :ended-by]))
            "and what it reports afterwards is discarded")))))

(deftest a-run-the-runner-ended-is-recorded-by-why-even-when-the-reason-cannot-be-kept
  (with-core [{:keys [s cmd! root]} {}]
    (let [rdir (turn/run-dir (turn/turn-dir root "ws" "t") 1)]
      (doseq [c (sessions/ready {:command :open-unit :unit "u" :project "p" :goal "g"} "/tmp")] (cmd! "ws" c))
      ;; The run's directory cannot take the kept reason: the reason decided in memory is the one.
      (cmd! "ws" {:command :start-job :job "t" :unit "u"
                  :spec (spec (str "mkdir " rdir "/ended-by; echo '{:outcome :completed}'; sleep 30")
                              :deadline-ms 500)})
      (is (await-until #(= :cancelled (:status (turn-of s "ws" "t"))) 10000))
      (is (= {:reason :deadline} (:detail (turn-of s "ws" "t")))))))

(def settling-fake
  "`fake`, reading a run as settled once the last line of its output is an outcome."
  (assoc fake :settled? (fn [rdir] (some? ((:outcome fake) rdir)))))

(defn- alive? [pid] (boolean (some-> (ProcessHandle/of pid) (.orElse nil) .isAlive)))

(deftest a-run-ended-before-it-can-be-reached-is-ended-once-it-can
  (with-core [{:keys [s cmd! root]} {:kill-grace-ms 5000}]
    (let [rdir (turn/run-dir (turn/turn-dir root "ws" "t") 1)
          real (io/file (temp-dir) "real")]
      (doseq [c (sessions/ready {:command :open-unit :unit "u" :project "p" :goal "g"} "/tmp")] (cmd! "ws" c))
      ;; Its pid is out of reach for a second, as before the wrapper publishes it.
      (cmd! "ws" {:command :start-job :job "t" :unit "u"
                  :spec (spec (str "echo $$ > " real "; mv " rdir "/pid " rdir "/pid.away; sleep 1; "
                                   "mv " rdir "/pid.away " rdir "/pid; sleep 300"))})
      (is (await-until #(and (.exists real) (.exists (io/file rdir "pid.away"))) 10000))
      (cmd! "ws" {:command :hold-unit :unit "u"})
      (let [pid (parse-long (str/trim (slurp real)))]
        (is (await-until #(not (alive? pid)) 4000) "the end reaches it once its process can be reached")
        (Thread/sleep 300)
        (is (nil? (:stuck (turn-of s "ws" "t"))) "and it is never reported stuck")))))

(deftest a-run-that-gave-its-final-answer-ends-whatever-it-left-running
  (with-core [{:keys [s cmd! root]} {:executors {:fake settling-fake} :settle-ms 200 :check-ms 50}]
    (let [child-f (io/file (temp-dir) "child")]
      (doseq [c (sessions/ready {:command :open-unit :unit "u" :project "p" :goal "g"} "/tmp")] (cmd! "ws" c))
      ;; The agent answers, and a watcher it started holds it open: it waits on the watcher.
      (cmd! "ws" {:command :start-job :job "t" :unit "u"
                  :spec (spec (str "sleep 300 & echo $! > " child-f "; "
                                   "echo '{:outcome :completed :detail {:summary \"done\"}}'; wait"))})
      (is (await-until #(= :completed (:status (turn-of s "ws" "t"))) 10000)
          "the core ends the run and records the outcome its output carries")
      (is (= {:summary "done"} (:detail (turn-of s "ws" "t"))))
      (is (= {:kind :deciding} (d/activity (store/state s "ws")))
          "and the conductor is owed the job's end")
      (let [child (parse-long (str/trim (slurp child-f)))]
        (is (await-until #(not (alive? child)) 5000) "the watcher it left is ended with it")))))

(def answer-fake
  "`fake` whose outcome is the last line of output that is an EDN map, whatever follows it, and
   which reads a run as settled once it has one: an agent whose answer stands while something it
   left keeps writing to its output."
  (let [outcome (fn [rdir]
                  (let [f (io/file rdir "out")]
                    (when (.exists f)
                      (last (filter map? (map #(try (edn/read-string %) (catch Exception _ nil))
                                              (str/split-lines (slurp f))))))))]
    (assoc fake :outcome outcome :settled? (comp some? outcome))))

(deftest a-run-ends-at-its-final-answer-while-what-it-left-keeps-writing
  (with-core [{:keys [s cmd!]} {:executors {:fake answer-fake} :settle-ms 300 :check-ms 50}]
    (let [child-f (io/file (temp-dir) "child")]
      (doseq [c (sessions/ready {:command :open-unit :unit "u" :project "p" :goal "g"} "/tmp")] (cmd! "ws" c))
      ;; The watcher holds the run's stdout and writes to it every 50 ms, so the output never rests.
      (cmd! "ws" {:command :start-job :job "t" :unit "u"
                  :spec (spec (str "(while :; do echo tick; sleep 0.05; done) & echo $! > " child-f "; "
                                   "echo '{:outcome :completed :detail {:summary \"done\"}}'; wait"))})
      (is (await-until #(= :completed (:status (turn-of s "ws" "t"))) 5000)
          "the window runs from the answer, not from the output's last change")
      (is (= {:summary "done"} (:detail (turn-of s "ws" "t"))))
      (try
        (let [child (parse-long (str/trim (slurp child-f)))]
          (is (await-until #(not (alive? child)) 5000) "and the writer it left is ended with it"))
        (finally
          ;; A run the core did not end is left by stopping the runner, so a failure here would
          ;; otherwise leave the tick loop — and the run waiting on it — alive past the suite.
          (when-let [child (some-> (when (.exists child-f) (slurp child-f)) str/trim parse-long)]
            (some-> (ProcessHandle/of child) (.orElse nil) .destroyForcibly)))))))

(deftest a-run-still-working-is-not-ended
  (with-core [{:keys [s cmd!]} {:executors {:fake settling-fake} :settle-ms 200 :check-ms 50}]
    (doseq [c (sessions/ready {:command :open-unit :unit "u" :project "p" :goal "g"} "/tmp")] (cmd! "ws" c))
    (cmd! "ws" {:command :start-job :job "t" :unit "u" :spec (spec "echo working; sleep 1; echo '{:outcome :completed}'")})
    (Thread/sleep 600)
    (is (= :running (:status (turn-of s "ws" "t"))) "output that is no final answer is not settled")
    (is (await-until #(= :completed (:status (turn-of s "ws" "t"))) 10000))))

(deftest a-run-that-cannot-be-ended-reads-stuck
  (with-core [{:keys [s cmd! root]} {:kill-grace-ms 200}]
    (let [rdir (turn/run-dir (turn/turn-dir root "ws" "t") 1)
          real (io/file (temp-dir) "real")]
      (doseq [c (sessions/ready {:command :open-unit :unit "u" :project "p" :goal "g"} "/tmp")] (cmd! "ws" c))
      ;; The run's handle names a process that is not it, so ending it reaches nothing.
      (cmd! "ws" {:command :start-job :job "t" :unit "u"
                  ;; The deadline must fire only once both files are written, or the kill reaches
                  ;; the real process; a few seconds leaves a loaded host room to run two echoes.
                  :spec (spec (str "echo $$ > " real "; echo 2147483646 > " rdir "/pid; sleep 300")
                              :deadline-ms 5000)})
      (is (await-until #(:stuck (turn-of s "ws" "t")) 20000))
      (is (= {:attempt 1 :reason :deadline} (:stuck (turn-of s "ws" "t"))))
      (is (= :running (:status (turn-of s "ws" "t"))))
      (is (= :stuck (:kind (d/activity (store/state s "ws")))) "it reads stuck, not working")
      (testing "and once it does end, its outcome is recorded as usual"
        (.destroyForcibly (.get (ProcessHandle/of (parse-long (str/trim (slurp real))))))
        (is (await-until #(= :cancelled (:status (turn-of s "ws" "t"))) 10000))
        (is (= {:reason :deadline} (:detail (turn-of s "ws" "t"))))
        (is (not= :stuck (:kind (d/activity (store/state s "ws")))))))))

(deftest a-starting-daemon-takes-back-what-the-last-one-left
  (let [dir (temp-dir) root (str dir "/turns") db (str dir "/core.db")
        s (store/open db)
        w (writer/start s {})
        n (atom 0)
        cmd! (fn [c] (deref (writer/submit! w {:key (str "k" (swap! n inc)) :ws "ws" :command c}) 10000 nil))
        ;; The daemon that dies: its runner launches, and nothing it reports reaches the store.
        dead (turn/start {:root root :executors {:fake fake} :submit (fn [_] nil)})]
    (try
      (doseq [u ["a" "b" "c" "d"]
              c (sessions/ready {:command :open-unit :unit u :project "p" :goal "g"} "/tmp")]
        (cmd! c))
      (cmd! {:command :start-job :job "still-running" :unit "a" :spec (spec "sleep 4; echo '{:outcome :completed}'")})
      (cmd! {:command :start-job :job "ended-meanwhile" :unit "b" :spec (spec "echo '{:outcome :completed}'")})
      (cmd! {:command :start-job :job "ended-mute" :unit "c" :spec (spec "true")})
      (turn/changed! dead [{:ws "ws" :state (store/state s "ws")}])
      (cmd! {:command :start-job :job "never-started" :unit "d" :spec (spec "echo '{:outcome :completed}'")})
      (Thread/sleep 500)
      (turn/stop! dead)
      (let [live (turn/start {:root root :executors {:fake fake} :submit #(writer/submit! w %)})
            st #(get-in (store/state s "ws") [:jobs % :status])]
        (try
          (turn/take-back! live "ws" (store/state s "ws"))
          (turn/changed! live [{:ws "ws" :state (store/state s "ws")}])
          (is (await-until #(= :completed (st "ended-meanwhile")) 5000) "ended while no daemon held it")
          (is (await-until #(= :failed (st "ended-mute")) 5000))
          (is (contains? (get-in (store/state s "ws") [:units "c" :unknowns]) (d/attempt-unknown-key "ended-mute" 1))
              "a run that ended without an outcome leaves its actions unknown")
          (is (await-until #(= :failed (st "never-started")) 5000))
          (is (= {:reason :never-started} (get-in (store/state s "ws") [:jobs "never-started" :detail])))
          (is (= :running (st "still-running")) "a run that still runs is reattached")
          (is (await-until #(= :completed (st "still-running")) 10000) "and recorded when it ends")
          (is (not (.exists (io/file (turn/run-dir (turn/turn-dir root "ws" "never-started") 1) "launched")))
              "nothing is started again")
          (finally (turn/stop! live))))
      (finally (writer/stop! w) (store/close s)))))

;; A run the store read as waiting, whose wait ended while no daemon watched it, is told admitted
;; by the daemon that takes it back: the store's reading is where the watcher starts from.
(deftest a-taken-back-run-whose-wait-ended-unwatched-reads-working
  (let [dir (temp-dir) root (str dir "/turns") db (str dir "/core.db")
        s (store/open db)
        w (writer/start s {})
        n (atom 0)
        cmd! (fn [c] (deref (writer/submit! w {:key (str "k" (swap! n inc)) :ws "ws" :command c}) 10000 nil))
        dead (turn/start {:root root :executors {:fake fake} :submit (fn [_] nil)})]
    (try
      (doseq [c (sessions/ready {:command :open-unit :unit "u" :project "p" :goal "g"} "/tmp")] (cmd! c))
      (cmd! {:command :start-job :job "t" :unit "u" :spec (spec "sleep 6; echo '{:outcome :completed}'")})
      (turn/changed! dead [{:ws "ws" :state (store/state s "ws")}])
      (is (await-until #(.exists (io/file (turn/run-dir (turn/turn-dir root "ws" "t") 1) "pid")) 10000))
      ;; What the dead daemon's watcher told the store before it died; the wait has since ended.
      (cmd! {:command :record-waiting :job "t" :attempt 1 :waiting? true})
      (turn/stop! dead)
      (is (= :waiting-memory (:kind (d/activity (store/state s "ws")))))
      (let [live (turn/start {:root root :executors {:fake fake} :submit #(writer/submit! w %)})]
        (try
          (turn/take-back! live "ws" (store/state s "ws"))
          (is (await-until #(= :working (:kind (d/activity (store/state s "ws")))) 4000)
              "read as working, not as waiting for memory")
          (finally (turn/stop! live))))
      (finally (writer/stop! w) (store/close s)))))

;; ── a scope per run ──────────────────────────────────────────────────────────

(defn- test-scope
  "A scope capped at `cap` where this host's user systemd manager gives one; nil, and the test
   skips, where it does not."
  [cap]
  (or (turn/probe-scope "systemd-run" cap)
      (do (println "skipped: no user systemd manager to give a run a scope") nil)))

(def ^:private own-cgroup "cut -d: -f3 /proc/self/cgroup; cat /sys/fs/cgroup$(cut -d: -f3 /proc/self/cgroup)/pids.max")

(deftest a-run-starts-in-a-scope-of-its-own-under-its-cap
  (when-let [scope (test-scope 50)]
    (with-core [{:keys [s cmd! root]} {:scope scope}]
      (doseq [c (sessions/ready {:command :open-unit :unit "u" :project "p" :goal "g"} "/tmp")] (cmd! "ws" c))
      (cmd! "ws" {:command :start-job :job "t" :unit "u" :spec (spec (str own-cgroup "; echo '{:outcome :completed}'"))})
      (is (await-until #(= :completed (:status (turn-of s "ws" "t"))) 10000))
      (let [[cg cap] (str/split-lines (slurp (io/file (turn/run-dir (turn/turn-dir root "ws" "t") 1) "out")))]
        (is (= {:kind :run :parts ["ws" "t" "1"]} (proc/scope-owner cg))
            "its own scope, named for the run, which the name gives back")
        (is (= "50" cap) "under its own cap")))))

(deftest a-run-past-its-memory-cap-dies-alone-as-any-dying-run
  ;; Host test (design seq 68, a-capped-job-dies-alone, accepted until the build): the run's scope is
  ;; capped at 64M; the run asks for 400M, the kernel kills its scope whole, the runner reports an
  ;; ordinary :failed, and this JVM — the core here — and a sibling run go on.
  (when-let [scope (turn/probe-scope "systemd-run" 50 "64M")]
    (let [child-f (java.io.File/createTempFile "big-run-child" ".pid")]
    (with-core [{:keys [s cmd! root]} {:scope scope}]
      (doseq [u ["u" "v"] c (sessions/ready {:command :open-unit :unit u :project "p" :goal "g"} "/tmp")] (cmd! "ws" c))
      (cmd! "ws" {:command :start-job :job "big" :unit "u"
                  :spec (spec (str "sleep 60 & echo $! > " child-f "; "
                                   "python3 -c 'x = bytearray(400*1024*1024); print(\"{:outcome :completed}\")'"))})
      (cmd! "ws" {:command :start-job :job "small" :unit "v" :spec (spec "sleep 1; echo '{:outcome :completed}'")})
      (is (await-until #(= :failed (:status (turn-of s "ws" "big"))) 15000) "an ordinary failed run")
      (is (= :ended-without-outcome (get-in (turn-of s "ws" "big") [:detail :reason]))
          "the outcome its output carries: none")
      (let [child (parse-long (str/trim (slurp child-f)))]
        (is (some? child))
        (is (await-until #(not (.isPresent (ProcessHandle/of child))) 5000)
            "every process of its scope went with it"))
      (is (await-until #(= :completed (:status (turn-of s "ws" "small"))) 10000) "a sibling run goes on")
      (is (.isAlive (ProcessHandle/current)) "and so does the core")))))

(deftest a-runs-processes-rank-900
  ;; Host test (ranks-order-the-host-oom): the wrapper, the run it forks and the run's own child.
  (when-let [scope (test-scope 50)]
    (with-core [{:keys [s cmd! root]} {:scope scope}]
      (doseq [c (sessions/ready {:command :open-unit :unit "u" :project "p" :goal "g"} "/tmp")] (cmd! "ws" c))
      (cmd! "ws" {:command :start-job :job "t" :unit "u"
                  :spec (spec (str "cat /proc/$PPID/oom_score_adj /proc/self/oom_score_adj; "
                                   "sh -c 'cat /proc/self/oom_score_adj'; echo '{:outcome :completed}'"))})
      (is (await-until #(= :completed (:status (turn-of s "ws" "t"))) 10000))
      (is (= ["900" "900" "900"]
             (take 3 (str/split-lines (slurp (io/file (turn/run-dir (turn/turn-dir root "ws" "t") 1) "out")))))))))

(deftest a-scoped-run-is-cancelled-through-the-port
  (when-let [scope (test-scope 50)]
    (with-core [{:keys [s cmd! root]} {:scope scope}]
      (doseq [c (sessions/ready {:command :open-unit :unit "u" :project "p" :goal "g"} "/tmp")] (cmd! "ws" c))
      (cmd! "ws" {:command :start-job :job "t" :unit "u" :spec (spec "sleep 30")})
      (let [pid-f (io/file (turn/run-dir (turn/turn-dir root "ws" "t") 1) "pid")]
        (is (await-until #(.exists pid-f) 10000))
        (let [ph (.get (ProcessHandle/of (parse-long (str/trim (slurp pid-f)))))
              child (await-until #(first (iterator-seq (.iterator (.descendants ph)))) 5000)]
          (is (some? child) "the wrapper waits on the run it forked")
          (cmd! "ws" {:command :hold-unit :unit "u"})
          (is (await-until #(not (or (.isAlive ph) (.isAlive ^ProcessHandle child))) 10000)
              "the wrapper and its run are ended")
          (is (await-until #(= {:status :cancelled :ended-by :takeover}
                               (select-keys (turn-of s "ws" "t") [:status :ended-by]))
                           5000)))))))

(deftest a-starting-daemon-takes-back-runs-in-their-own-scopes
  (when-let [scope (test-scope 5)]
    (let [dir (temp-dir) root (str dir "/turns") db (str dir "/core.db")
          s (store/open db)
          w (writer/start s {})
          n (atom 0)
          cmd! (fn [c] (deref (writer/submit! w {:key (str "k" (swap! n inc)) :ws "ws" :command c}) 10000 nil))
          ;; the admission wrapper's own threads would count against these tiny caps, which are
          ;; set to what each run itself forks
          dead (turn/start {:root root :executors {:fake fake} :submit (fn [_] nil) :scope scope :admit identity})]
      (try
        (doseq [u ["a" "b" "c"]
                c (sessions/ready {:command :open-unit :unit u :project "p" :goal "g"} "/tmp")]
          (cmd! c))
        (cmd! {:command :start-job :job "still-running" :unit "a"
               :spec (spec (str "{ " own-cgroup "; } >&2; sleep 2; echo '{:outcome :completed}'"))})
        (cmd! {:command :start-job :job "refused-meanwhile" :unit "b"
               :spec (spec "exec 2>/dev/null; for i in 1 2 3 4 5 6; do sleep 1 & done; wait")})
        (cmd! {:command :start-job :job "refused-while-watched" :unit "c"
               :spec (spec "sleep 2; exec 2>/dev/null; for i in 1 2 3 4 5 6; do sleep 1 & done; wait")})
        (turn/changed! dead [{:ws "ws" :state (store/state s "ws")}])
        (Thread/sleep 1500)
        (turn/stop! dead)
        (let [live (turn/start {:root root :executors {:fake fake} :submit #(writer/submit! w %)
                                :refusals (constantly nil) :scope scope :admit identity})
              t #(get-in (store/state s "ws") [:jobs %])]
          (try
            (turn/take-back! live "ws" (store/state s "ws"))
            (is (await-until #(= :failed (:status (t "refused-meanwhile"))) 5000) "ended while no daemon held it")
            (is (= :resource-exhausted (get-in (t "refused-meanwhile") [:detail :reason])))
            (is (= :running (:status (t "still-running"))) "a scoped run that still runs is reattached")
            (is (await-until #(= :completed (:status (t "still-running"))) 10000) "and recorded when it ends")
            (is (re-find #"\.scope\n" (slurp (io/file (turn/run-dir (turn/turn-dir root "ws" "still-running") 1) "err")))
                "from inside its own scope")
            (is (await-until #(= :failed (:status (t "refused-while-watched"))) 10000))
            (is (= :resource-exhausted (get-in (t "refused-while-watched") [:detail :reason]))
                "refused at its own cap after the take-back")
            (finally (turn/stop! live))))
        (finally (writer/stop! w) (store/close s))))))

(deftest a-runs-scope-is-a-capped-job-in-the-jobs-slice
  (let [argv (turn/scope-argv {:systemd-run "systemd-run" :tasks-max 8000} "/root/p%2Fws-1/turn+a/1" "job a" 1)
        props (set (map second (filter #(= "-p" (first %)) (partition 2 1 argv))))
        unit (some #(second (re-matches #"--unit=(.*)" %)) argv)]
    (is (= "12G" turn/run-memory-max))
    (is (some #{"--slice=nido-jobs.slice"} argv))
    (is (= #{"IOAccounting=yes" "TasksMax=8000" "MemoryMax=12G" "MemorySwapMax=0" "OOMPolicy=kill"} props))
    (is (= {:kind :run :parts ["p/ws-1" "job a" "1"]} (proc/scope-owner unit))
        "named by platform-process for the run's stream, job and number")
    (is (not= unit (some #(second (re-matches #"--unit=(.*)" %))
                         (turn/scope-argv {:systemd-run "systemd-run" :tasks-max 8000} "/root/p%2Fws-1/turn+a/1" "job a" 1)))
        "no two runs share a scope")
    (is (re-find #"^echo 900 > /proc/self/oom_score_adj" (nth argv (- (count argv) 2)))
        "the job's rank is platform-process's prefix, not the wrapper's")
    (is (not (str/includes? @#'turn/wrapper "oom_score_adj")) "core-turn's wrapper writes no rank")))

(deftest the-live-runs-are-named-for-the-start-sweep-to-spare
  (with-core [{:keys [s cmd! root]} {:scope nil}]
    (doseq [c (sessions/ready {:command :open-unit :unit "u" :project "p" :goal "g"} "/tmp")] (cmd! "ws" c))
    (cmd! "ws" {:command :start-job :job "t" :unit "u" :spec (spec "sleep 2; echo '{:outcome :completed}'")})
    (let [pid-f (io/file (turn/run-dir (turn/turn-dir root "ws" "t") 1) "pid")]
      (is (await-until #(.exists pid-f) 10000))
      (is (= [(parse-long (str/trim (slurp pid-f)))] (turn/live-run-pids root)) "its wrapper, while it runs")
      (is (await-until #(= :completed (:status (turn-of s "ws" "t"))) 10000))
      (is (await-until #(empty? (turn/live-run-pids root)) 5000) "and nothing once it has ended"))))

(deftest without-a-user-systemd-manager-runs-start-as-before
  (is (nil? (turn/probe-scope nil 8000)) "no systemd-run")
  (is (nil? (turn/probe-scope "/nonexistent/systemd-run" 8000)) "no such binary")
  (is (nil? (turn/probe-scope "false" 8000)) "a systemd-run whose manager does not answer")
  (is (= [] (turn/scope-argv nil "/r" "t" 1)))
  (is (some #{"--expand-environment=no"} (turn/scope-argv {:systemd-run "systemd-run" :tasks-max 8} "/r" "t" 1))
      "a scoped run's command reaches it verbatim: systemd-run expands no `$` in it")
  (is (= 8000 turn/run-tasks-max))
  (with-core [{:keys [s cmd! root]} {:scope nil}]
    ;; The core here is this JVM, so its run belongs in the cgroup this JVM is in — which is a
    ;; `nido-run-` scope when the suite itself runs as a scoped job. procfs answers
    ;; `available()` with EINVAL, so the file is read through NIO rather than slurped. A run's
    ;; scope name holds a `:` (`nido-run-run:nido…`), so both sides keep every field past the
    ;; second.
    (let [cg (java.nio.file.Paths/get "/proc/self/cgroup" (make-array String 0))
          parent (when (java.nio.file.Files/exists cg (make-array java.nio.file.LinkOption 0))
                   (-> (java.nio.file.Files/readAllLines cg) first (str/split #":" 3) (get 2)))]
      (doseq [c (sessions/ready {:command :open-unit :unit "u" :project "p" :goal "g"} "/tmp")] (cmd! "ws" c))
      (cmd! "ws" {:command :start-job :job "t" :unit "u" :spec (spec "cut -d: -f3- /proc/self/cgroup 2>/dev/null; echo '{:outcome :completed}'")})
      (is (await-until #(= :completed (:status (turn-of s "ws" "t"))) 10000))
      (let [rdir (turn/run-dir (turn/turn-dir root "ws" "t") 1)
            run (when parent (first (str/split-lines (slurp (io/file rdir "out")))))]
        (is (= parent run) "in the core's cgroup")
        (is (not (.exists (io/file rdir "pid-refusals"))) "and its wrapper became the run, as before")))))

(deftest a-run-the-runner-ended-keeps-why-across-a-restart
  (let [dir (temp-dir) root (str dir "/turns") db (str dir "/core.db")
        s (store/open db)
        w (writer/start s {})
        n (atom 0)
        cmd! (fn [c] (deref (writer/submit! w {:key (str "k" (swap! n inc)) :ws "ws" :command c}) 10000 nil))
        dead (turn/start {:root root :executors {:fake fake} :submit (fn [_] nil)})
        rdir (turn/run-dir (turn/turn-dir root "ws" "t") 1)]
    (try
      (doseq [c (sessions/ready {:command :open-unit :unit "u" :project "p" :goal "g"} "/tmp")] (cmd! c))
      (cmd! {:command :start-job :job "t" :unit "u"
             :spec (spec "echo '{:outcome :completed :detail {:summary \"done\"}}'; sleep 30" :deadline-ms 1500)})
      (turn/changed! dead [{:ws "ws" :state (store/state s "ws")}])
      (Thread/sleep 500)
      (turn/stop! dead)
      ;; The dead daemon had ended it as settled; its deadline passes while no daemon holds it.
      (spit (io/file rdir "ended-by") "settled")
      (Thread/sleep 1200)
      (let [live (turn/start {:root root :executors {:fake fake} :submit #(writer/submit! w %)})]
        (try
          (turn/take-back! live "ws" (store/state s "ws"))
          (is (await-until #(= :completed (get-in (store/state s "ws") [:jobs "t" :status])) 10000)
              "ended again as settled, not relabelled by its deadline: the outcome is its output's")
          (finally (turn/stop! live))))
      (finally (writer/stop! w) (store/close s)))))

(deftest one-runs-unreadable-state-does-not-stop-recovery
  (let [dir (temp-dir) root (str dir "/turns") db (str dir "/core.db")
        s (store/open db)
        w (writer/start s {})
        n (atom 0)
        cmd! (fn [c] (deref (writer/submit! w {:key (str "k" (swap! n inc)) :ws "ws" :command c}) 10000 nil))
        dead (turn/start {:root root :executors {:fake fake} :submit (fn [_] nil)})
        st #(get-in (store/state s "ws") [:jobs % :status])]
    (try
      (doseq [u ["a" "b"]
              c (sessions/ready {:command :open-unit :unit u :project "p" :goal "g"} "/tmp")]
        (cmd! c))
      (cmd! {:command :start-job :job "damaged" :unit "a" :spec (spec "sleep 1; echo '{:outcome :completed}'")})
      (cmd! {:command :start-job :job "sound" :unit "b" :spec (spec "sleep 1; echo '{:outcome :completed}'")})
      (turn/changed! dead [{:ws "ws" :state (store/state s "ws")}])
      (Thread/sleep 500)
      (turn/stop! dead)
      ;; Its kept reason cannot be read: a directory where the file belongs.
      (.mkdirs (io/file (turn/run-dir (turn/turn-dir root "ws" "damaged") 1) "ended-by"))
      (let [live (turn/start {:root root :executors {:fake fake} :submit #(writer/submit! w %)})]
        (try
          (turn/take-back! live "ws" (store/state s "ws"))
          (is (await-until #(= :completed (st "sound")) 5000) "every other run is taken back")
          (is (await-until #(= :completed (st "damaged")) 5000) "and the damaged one is still watched")
          (finally (turn/stop! live))))
      (finally (writer/stop! w) (store/close s)))))

;; ── the Claude adapter ───────────────────────────────────────────────────────

(defn- write-out! [rdir & events]
  (.mkdirs (io/file rdir))
  (spit (io/file rdir "out") (str/join "\n" (map json/write-str events))))

(deftest claude-output-is-parsed-at-the-port
  (let [{:keys [outcome launch]} (claude/executor {:claude-bin "claude" :bb-bin "bb" :src "/src"})
        rdir (str (temp-dir) "/run-1")]
    (testing "a deferred ask is the outcome asked, carrying the call"
      (write-out! rdir {:type "system" :subtype "init"}
                  {:type "result" :subtype "success" :is_error false :stop_reason "tool_deferred"
                   :deferred_tool_use {:id "toolu_1" :name "mcp__nido__ask"
                                       :input {:question "SQLite or Postgres?" :explored "x" :options ["a" "b"] :recommendation "a"}}})
      (is (= {:outcome :asked :call {:id "toolu_1" :question "SQLite or Postgres?" :explored "x" :options ["a" "b"] :recommendation "a"}}
             (outcome rdir))))
    (testing "a finished run"
      (write-out! rdir {:type "result" :subtype "success" :is_error false :stop_reason "end_turn" :result "done"})
      (is (= {:outcome :completed :detail {:summary "done"}} (outcome rdir))))
    (testing "an error, another deferred tool, and no result at all"
      (write-out! rdir {:type "result" :subtype "error_max_turns" :is_error true :result "too long"})
      (is (= :failed (:outcome (outcome rdir))))
      (write-out! rdir {:type "result" :subtype "success" :stop_reason "tool_deferred" :deferred_tool_use {:name "Bash"}})
      (is (= {:outcome :failed :detail {:reason :deferred-another-tool :tool "Bash"}} (outcome rdir)))
      (write-out! rdir {:type "assistant"})
      (is (nil? (outcome rdir)) "no outcome: the runner records it failed with its actions unknown"))
    (testing "a first run records a session; a later one resumes it without a prompt"
      (let [tdir (temp-dir)
            l1 (launch {:turn-dir tdir :run-dir (str tdir "/run-1") :run 1 :spec {:instructions "do it"}})
            sid (get (:files l1) (str tdir "/claude-session-id"))
            _ (spit (str tdir "/claude-session-id") sid)
            l2 (launch {:turn-dir tdir :run-dir (str tdir "/run-2") :run 2 :spec {:instructions "do it"}
                        :resolution {:answered "Postgres"} :resolved-call "toolu_1"})]
        (is (= ["--session-id" sid "--" "do it"] (take-last 4 (:argv l1))))
        (is (= ["--resume" sid] (take-last 2 (:argv l2))))
        (is (some #{"--dangerously-skip-permissions"} (:argv l2)) "the permission policy is passed on every run")
        (is (= {:call "toolu_1" :text "Answer: Postgres"}
               (edn/read-string (get (:files l2) (str tdir "/run-2/resolution.edn")))))))))

(deftest a-prompt-with-images-goes-in-on-stdin
  (let [png (apply str (repeat 64 "b"))
        gone (apply str (repeat 64 "c"))
        {:keys [launch]} (claude/executor {:src "/src" :image (fn [d] (when (= d png) {:mime "image/png" :data "AAAA"}))})
        tdir (temp-dir)
        in   (str tdir "/run-1/in.jsonl")
        l (launch {:turn-dir tdir :run-dir (str tdir "/run-1") :run 1
                   :spec {:instructions "what is this?" :images [png gone]}})
        msg (json/read-str (get (:files l) in) :key-fn keyword)
        [sh c script argv0 f & supervised] (:argv l)]
    (is (= ["/bin/sh" "-c" "sh" in] [sh c argv0 f])
        "its own command line redirects the prompt's file onto its stdin")
    (is (= ["bb" "--classpath" "/src" "-m" "nido.executor.claude" "supervise" "claude"] (take 7 supervised))
        "onto the supervisor's, which passes it to Claude")
    (is (= ["--input-format" "stream-json"] (take-last 2 (:argv l))) "no positional prompt")
    (is (= [{:type "text" :text "what is this?"}
            {:type "image" :source {:type "base64" :media_type "image/png" :data "AAAA"}}
            {:type "text" :text (str "(image " gone " is no longer kept)")}]
           (get-in msg [:message :content])))
    (testing "the redirect gives the program the file as its stdin"
      (spit (io/file tdir "probe") "hello\n")
      (let [p (-> (ProcessBuilder. ^java.util.List [sh c script argv0 (str tdir "/probe") "cat"])
                  (.redirectInput (java.lang.ProcessBuilder$Redirect/from (io/file "/dev/null")))
                  .start)]
        (is (= "hello\n" (slurp (.getInputStream p))))))
    (testing "a prompt without images is the positional one it always was"
      (let [l (launch {:turn-dir tdir :run-dir (str tdir "/run-1") :run 1 :spec {:instructions "x"}})]
        (is (= ["supervise" "claude"] (take 2 (drop 5 (:argv l)))))
        (is (= ["--" "x"] (take-last 2 (:argv l))))))))

(deftest the-hook-allows-only-the-resolved-call
  (let [rdir (temp-dir)]
    (is (= "defer" (get-in (claude/hook-decision rdir {:tool_use_id "toolu_1" :tool_input {:question "Go?"}})
                           [:hookSpecificOutput :permissionDecision]))
        "an ask with no resolution ends the run")
    (spit (io/file rdir "resolution.edn") (pr-str {:call "toolu_1" :text "Answer: yes"}))
    (is (= {:permissionDecision "allow" :updatedInput {:question "q" :answer "Answer: yes"}}
           (select-keys (:hookSpecificOutput (claude/hook-decision rdir {:tool_use_id "toolu_1" :tool_input {:question "q"}}))
                        [:permissionDecision :updatedInput])))
    (is (= "defer" (get-in (claude/hook-decision rdir {:tool_use_id "toolu_2" :tool_input {:question "Go?"}})
                           [:hookSpecificOutput :permissionDecision]))
        "a later ask in the resumed run is not answered by the earlier resolution")))

(deftest the-hook-denies-a-malformed-ask-back-to-its-author
  (let [rdir (temp-dir)
        decide #(:hookSpecificOutput (claude/hook-decision rdir {:tool_use_id "toolu_1" :tool_input %}))]
    (testing "a question over the cap is denied, the reason naming the field"
      (let [h (decide {:question (str (apply str (repeat 241 "x")) "?") :explored "x"})]
        (is (= "deny" (:permissionDecision h)))
        (is (str/includes? (:permissionDecisionReason h) "`question` is 242 characters"))))
    (testing "an entry of questions on two lines is denied, naming the entry"
      (let [h (decide {:question "Two decisions?" :explored "x"
                       :questions [{:question "A?" :options [{:option "a"}]}
                                   {:question "The review loop stopped.\nB?" :options [{:option "b"}]}]})]
        (is (= "deny" (:permissionDecision h)))
        (is (str/includes? (:permissionDecisionReason h) "`questions` entry 2"))
        (is (not (str/includes? (:permissionDecisionReason h) "entry 1")))))
    (testing "a question with no '?' is denied"
      (is (= "deny" (:permissionDecision (decide {:question "Pick one" :explored "x"})))))
    (testing "a well-formed ask with no recommendation is deferred"
      (is (= "defer" (:permissionDecision (decide {:question "Go?" :explored "x" :options [{:option "y"}]})))))
    (testing "the resolved call is allowed as before, whatever its form"
      (spit (io/file rdir "resolution.edn") (pr-str {:call "toolu_1" :text "yes"}))
      (is (= "allow" (:permissionDecision (decide {:question "Go?"})))))))

(deftest the-stop-hook-asks-once-about-each-background-task
  (let [rdir (temp-dir)
        tail {:id "b1" :type "shell" :status "running" :description "follow the log" :command "tail -F /tmp/x.log"}
        loop {:id "b2" :type "shell" :status "running" :description "the review loop" :command "bb nido:review:loop"}]
    (is (nil? (claude/stop-decision rdir {:background_tasks []})) "nothing running: the response ends")
    (let [d (claude/stop-decision rdir {:background_tasks [tail]})]
      (is (= "block" (:decision d)) "a task still running at the end of a response is asked about")
      (is (str/includes? (:reason d) "tail -F /tmp/x.log"))
      (is (str/includes? (:reason d) "TaskStop"))
      (is (str/includes? (:reason d) "final answer again, in full")
          "the run's outcome is its last response, so the answer must be the response it ends on"))
    (testing "ended again over it: it is awaited, and not asked about again"
      (is (nil? (claude/stop-decision rdir {:stop_hook_active true :background_tasks [tail]})))
      (is (nil? (claude/stop-decision rdir {:background_tasks [tail]}))))
    (testing "a task started since is asked about, and only it: an awaited task is not presented again"
      (let [d (claude/stop-decision rdir {:background_tasks [tail loop]})]
        (is (= "block" (:decision d)))
        (is (str/includes? (:reason d) "bb nido:review:loop"))
        (is (not (str/includes? (:reason d) "tail -F /tmp/x.log")))))
    (testing "a task asked about is awaited when the model ends again over it, also when a new task is asked about then"
      (let [rdir (temp-dir)]
        (claude/stop-decision rdir {:background_tasks [tail]})
        (is (= "block" (:decision (claude/stop-decision rdir {:stop_hook_active true :background_tasks [tail loop]}))))
        (is (= ["b1"] (edn/read-string (slurp (io/file rdir "awaited.edn")))))))
    (testing "and a task that was stopped is never awaited"
      (let [rdir (temp-dir)]
        (claude/stop-decision rdir {:background_tasks [tail]})
        (is (nil? (claude/stop-decision rdir {:stop_hook_active true :background_tasks []})))
        (is (not (.exists (io/file rdir "awaited.edn"))))))))

(deftest a-claude-run-is-settled-at-a-final-answer-held-by-nothing-it-awaits
  (let [rdir (str (temp-dir) "/run-1")
        bg (fn [& ids] {:type "system" :subtype "background_tasks_changed" :tasks (mapv #(hash-map :task_id %) ids)})
        result {:type "result" :subtype "success" :stop_reason "end_turn" :result "done"}]
    (write-out! rdir {:type "system" :subtype "init"} {:type "assistant"})
    (is (not (claude/settled? rdir)) "mid-response")
    (write-out! rdir {:type "system" :subtype "init"} (bg "b1") result)
    (is (claude/settled? rdir) "answered, with a watcher it never said it waits for")
    (write-out! rdir {:type "system" :subtype "init"} (bg "b1") result {:type "system" :subtype "init"} {:type "assistant"})
    (is (not (claude/settled? rdir)) "woken again: working")
    (write-out! rdir (bg "b1") result {:type "system" :subtype "task_updated"} {:type "rate_limit_event"})
    (is (claude/settled? rdir) "bookkeeping after the answer is not work")
    (spit (io/file rdir "awaited.edn") (pr-str ["b1"]))
    (is (not (claude/settled? rdir)) "waiting on what it said it waits for")
    (write-out! rdir (bg "b1" "b2") result)
    (is (not (claude/settled? rdir)) "held by what it awaits, whatever else runs beside it")
    (write-out! rdir (bg "b2") result)
    (is (claude/settled? rdir) "but not by one it never said so of")
    (write-out! rdir (bg) result)
    (is (claude/settled? rdir) "nothing running: answered")
    (testing "every run hooks Stop and pins claude's own wait ceiling"
      (let [{:keys [launch]} (claude/executor {:src "/src" :bb-bin "bb"})
            tdir (temp-dir)
            l (launch {:turn-dir tdir :run-dir (str tdir "/run-1") :run 1 :spec {:instructions "x"}})
            settings (json/read-str (get (:files l) (str tdir "/run-1/settings.json")) :key-fn keyword)]
        (is (= "600000" (get-in l [:env "CLAUDE_CODE_PRINT_BG_WAIT_CEILING_MS"])))
        (is (str/ends-with? (get-in settings [:hooks :Stop 0 :hooks 0 :command])
                            (str "-m nido.executor.claude stop " tdir "/run-1")))))))

(deftest the-ask-tool-refuses-without-an-answer
  (is (= ["ask"] (map :name (get-in (ask-tool/respond {:id 1 :method "tools/list"}) [:result :tools]))))
  (is (true? (get-in (ask-tool/respond {:id 2 :method "tools/call" :params {:arguments {:question "q"}}}) [:result :isError])))
  (is (= "Answer: yes" (get-in (ask-tool/respond {:id 3 :method "tools/call" :params {:arguments {:answer "Answer: yes"}}})
                               [:result :content 0 :text])))
  (is (nil? (ask-tool/respond {:method "notifications/initialized"}))))

;; ── reconcile ────────────────────────────────────────────────────────────────

(deftest an-observation-expires-to-unknown
  (let [o (rec/observed :merged 1000 500)]
    (is (= :merged (rec/fact o 1200)))
    (is (rec/unknown? (rec/fact o 1500)) "past its hold it is unknown, not the last value seen")
    (is (rec/unknown? (rec/fact (rec/failed 1000 "gh timed out") 1001)))
    (is (rec/unknown? (rec/fact nil 0)) "never observed is unknown, not absent")))

(deftest a-call-past-its-deadline-is-unknown
  (is (= {:exit 0 :out "hi\n" :err ""} (rec/call! ["echo" "hi"] {:deadline-ms 5000})))
  (is (= {:unknown :deadline} (rec/call! ["sleep" "10"] {:deadline-ms 200})))
  (is (= :not-started (:unknown (rec/call! ["/no/such/binary"] {:deadline-ms 1000}))))
  (is (thrown? AssertionError (rec/call! ["echo"] {})) "no call without a deadline"))

(deftest a-reconciler-converges-on-events
  (let [seen (atom [])
        r (rec/start {:converge #(swap! seen into %)})]
    (rec/event! r :merged)
    (rec/event! r :exited)
    (rec/stop! r)
    (is (= [:merged :exited] @seen))))

