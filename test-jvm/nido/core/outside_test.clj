(ns nido.core.outside-test
  "The outside stratum: the Attempt executor against a fake executor whose Attempts are shell
   scripts started through platform-launch, the reaper, the Claude adapter's parsing and hook, the
   ask tool, and reconcile's observations."
  (:require [clojure.data.json :as json]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [nido.core.api :as api]
            [nido.core.ask-tool :as ask-tool]
            [nido.core.domain :as d]
            [nido.core.feed :as feed]
            [nido.core.reconcile :as rec]
            [nido.core.release :as release]
            [nido.core.store :as store]
            [nido.core.turn :as turn]
            [nido.core.writer :as writer]
            [nido.executor.claude :as claude]
            [nido.platform.clutch :as clutch]
            [nido.platform.core :as pcore]
            [nido.platform.enclosure]
            [nido.platform.launch :as launch]
            [nido.test.sessions :as sessions])
  (:import [java.lang ProcessHandle]
           [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]))

(defn- temp-dir [] (str (Files/createTempDirectory "nido-outside-" (make-array FileAttribute 0))))

(defn- last-map
  "The last line of `stdout` read as EDN, when that is a map."
  [stdout]
  (when-not (str/blank? stdout)
    (let [x (try (edn/read-string (last (str/split-lines stdout))) (catch Exception _ nil))]
      (when (map? x) x))))

(def fake
  "An executor whose Attempt is `sh -c` of the spec's instructions on the first Attempt, and of
   :on-resume (given the resolution in $RESOLUTION) on later ones. Its outcome is the last line of
   its stdout read as EDN, or nil when that is not an EDN map."
  {:launch  (fn [{:keys [attempt spec resolution]}]
              {:argv ["sh" "-c" (if (= 1 attempt) (:instructions spec) (:on-resume spec))]
               :env  {"RESOLUTION" (pr-str resolution)}})
   :outcome (fn [{:keys [stdout]}] (last-map stdout))})

(def patience-ms
  "How long a test waits for something that does come: a loaded machine is slow to start the
   processes an Attempt's start and end each take, so this is far past what they need. What a test
   starts to be ended by nido runs for longer than every wait it is in, so none passes because the
   process ended by itself."
  60000)

(defn- await-until [f ms]
  (let [end (+ (System/currentTimeMillis) ms)]
    (loop [] (or (f) (when (< (System/currentTimeMillis) end) (Thread/sleep 25) (recur))))))

(defn- admit-waiting!
  "Admit every Job of the committed changes `cs` that waits to be: the dispatcher's part, with a
   machine that fits every Request — every Job requests the machine's memory."
  [w cs]
  (doseq [{:keys [ws state]} cs
          t (vals (:jobs state))
          :when (= :pending (get-in t [:machine :state]))]
    (writer/submit! w {:key (str "admit/" ws "/" (:id t) "/" (:attempt t) "/"
                                 (count (get-in t [:machine :admissions])))
                       :ws ws :command {:command :admit-job :job (:id t)}})))

(defmacro ^:private with-core*
  [[binding opts] & body]
  `(let [dir# (temp-dir)
         root# (str dir# "/turns")
         s# (store/open (str dir# "/core.db"))
         runner-ref# (atom nil)
         w-ref# (atom nil)
         w# (reset! w-ref# (writer/start s# {:publish (fn [cs#]
                                                       (turn/changed! @runner-ref# cs#)
                                                       (admit-waiting! @w-ref# cs#))}))
         runner# (reset! runner-ref# (turn/start (merge {:root root# :executors {:fake fake}
                                                         :submit #(writer/submit! w# %)}
                                                        ~opts)))
         n# (atom 0)
         ~binding {:s s# :w w# :runner runner# :root root#
                   :cmd! (fn [ws# c#] (deref (writer/submit! w# {:key (str "test-" (swap! n# inc)) :ws ws# :command c#})
                                             patience-ms nil))}]
     (try ~@body
          (finally (turn/stop! runner#) (writer/stop! w#) (store/close s#)))))

(defn inside-an-enclosure
  "The Enclosure this JVM runs in, as the launcher reads it: the one it was started inside, or —
   for a JVM started in none, as `clojure -M:core-test` is — a test Enclosure of its own. `bb
   nido:test` starts the suite inside one, and an Attempt's end reads its Enclosure's members
   through bounded calls, which run only inside their caller's Enclosure: started in none, every
   such read was refused, retried for the whole kill grace, and a settled Attempt ended only after
   it — past the 10 s these tests wait."
  []
  (or (not-empty (System/getenv "NIDO_ENCLOSURE")) "nido-enc-test-outside"))

(defmacro with-core
  "`binding` destructures {:s store :w writer :runner :root :cmd!}: a writer publishing to an
   executor over `root`, and `cmd!` to submit a command to a stream and await its outcome. Every
   Job is admitted as soon as it waits. The launcher keeps its records under a home of the test's
   own, so one test's Attempt of a Job is never another's, and runs inside an Enclosure however
   the JVM was started (`inside-an-enclosure`)."
  [[binding opts] & body]
  `(with-redefs [pcore/nido-root (let [h# (temp-dir)] (fn [] h#))
                 launch/inherited-enclosure inside-an-enclosure]
    (with-core* [~binding ~opts] ~@body)))

(defn- turn-of [s ws t] (get-in (store/state s ws) [:jobs t]))

(defn- spec [instructions & {:as more}] (merge {:executor :fake :instructions instructions} more))

(defn- open! [cmd! & units]
  (doseq [u (or (seq units) ["u"])
          c (sessions/ready {:command :open-unit :unit u :project "p" :goal "g"} "/tmp")]
    (cmd! "ws" c)))

(defn- alive? [pid] (boolean (some-> (ProcessHandle/of pid) (.orElse nil) .isAlive)))

(defn- pid-in [f] (when (.exists (io/file f)) (some-> (slurp f) str/trim not-empty parse-long)))

(deftest an-attempt-starts-after-its-commit-through-the-launcher-and-its-outcome-is-recorded
  (with-core [{:keys [s cmd!]} {}]
    (open! cmd!)
    (cmd! "ws" {:command :start-job :job "t" :unit "u" :spec (spec "echo '{:outcome :completed :detail {:summary \"done\"}}'")})
    (is (await-until #(= :completed (:status (turn-of s "ws" "t"))) patience-ms))
    (is (= {:summary "done"} (:detail (turn-of s "ws" "t"))))
    (let [{[ended :as events] :events} (store/command-outcome s "outcome/ws/t/1")
          ;; the store keeps what the command decided; the AccountingRow is folded from it
          accounted (some #(when (= "t" (:job %)) %) (store/accounting s 0 Long/MAX_VALUE))]
      (is (= {:event :job-ended :job "t" :outcome :completed :detail {:summary "done"}}
             (dissoc ended :at))
          "the outcome is a command keyed by its Attempt")
      (is (= 1 (count (remove #(= :attempt-metered (:event %)) events)))
          "beside the Attempt's meter")
      (is (= {:job "t" :outcome :succeeded :attempts 1 :ws "ws"}
             (select-keys accounted [:job :outcome :attempts :ws]))
          "and the same commit accounts the Job"))
    (let [{:keys [enclosure bound attempt]} (:launch (turn-of s "ws" "t"))]
      (is (= 1 attempt))
      (is (string? enclosure) "its record names the Enclosure it ran in")
      (is (= (.pid (ProcessHandle/current)) (get-in bound [:launcher :pid]))
          "and the Launcher that awaited it: this process"))
    (is (some? (store/command-outcome s "attempt/ws/t/1")) "the record was committed before the start")
    (is (str/includes? (:stdout (launch/kept-record "ws/t" 1)) ":summary") "the launcher kept its stdout")
    (is (= :succeeded (get-in (turn-of s "ws" "t") [:machine :state]))
        "and the Job's machine, admitted by the dispatcher, ends it succeeded")))

(deftest a-spec-that-names-no-executor-runs-on-the-runners-default
  (with-core [{:keys [s cmd!]} {:default-executor :fake}]
    (open! cmd!)
    (cmd! "ws" {:command :start-job :job "t" :unit "u"
                :spec {:instructions "echo '{:outcome :completed :detail {:summary \"default\"}}'"}})
    (is (await-until #(= :completed (:status (turn-of s "ws" "t"))) patience-ms))
    (is (= {:summary "default"} (:detail (turn-of s "ws" "t"))))))

(deftest an-attempt-waits-for-its-admission
  (with-redefs [pcore/nido-root (let [h (temp-dir)] (fn [] h))]
   (let [dir (temp-dir)
        s (store/open (str dir "/core.db"))
        runner-ref (atom nil)
        w (writer/start s {:publish #(turn/changed! @runner-ref %)})
        runner (reset! runner-ref (turn/start {:root (str dir "/turns") :executors {:fake fake}
                                               :submit #(writer/submit! w %)}))
        n (atom 0)
        cmd! (fn [ws c] (deref (writer/submit! w {:key (str "k" (swap! n inc)) :ws ws :command c}) patience-ms nil))]
    (try
      (open! cmd!)
      (cmd! "ws" {:command :start-job :job "t" :unit "u" :spec (spec "echo '{:outcome :completed}'")})
      (Thread/sleep 500)
      (is (nil? (:started-ms (launch/kept-record "ws/t" 1))) "no Attempt starts before the dispatcher admits it")
      (cmd! "ws" {:command :admit-job :job "t"})
      (is (await-until #(= :completed (:status (turn-of s "ws" "t"))) patience-ms) "and it starts once admitted")
      (finally (turn/stop! runner) (writer/stop! w) (store/close s))))))

(deftest an-attempt-acts-for-the-clutch-of-the-core-that-starts-it
  ;; A core that resolved its clutch from its cwd, inside the home, starts an Attempt in a worktree
  ;; outside it: it is handed the clutch, or a nido verb under it would resolve none.
  (with-redefs [clutch/child-env (fn [& _] {"NIDO_HOME" "/nowhere-m" "NIDO_MACHINE" "/nowhere"})]
    (with-core [{:keys [s cmd!]} {}]
      (open! cmd!)
      (cmd! "ws" {:command :start-job :job "t" :unit "u"
                  :spec (spec "echo \"{:outcome :completed :detail {:home \\\"$NIDO_HOME\\\" :machine \\\"$NIDO_MACHINE\\\" :job \\\"$NIDO_CORE_JOB\\\" :ws \\\"$NIDO_CORE_WS\\\" :unit \\\"$NIDO_CORE_UNIT\\\"}}\""
                              :cwd "/tmp")})
      (is (await-until #(= :completed (:status (turn-of s "ws" "t"))) patience-ms))
      (is (= {:home "/nowhere-m" :machine "/nowhere" :job "t" :ws "ws" :unit "u"} (:detail (turn-of s "ws" "t")))))))

(def gated-claude
  "A stand-in for the `claude` program: it reads the settings file its arguments name, puts each
   shell command of its prompt — an EDN vector — to every Bash PreToolUse hook there as Claude Code
   does, and ends with what each hook answered. It runs none of the commands. NIDO_CORE_LOCAL,
   which the test suite sets, would give the hook a core of its own instead of this test's."
  (str "#!/usr/bin/env bb\n"
       (pr-str
        '(do
           (require '[babashka.process :as p] '[cheshire.core :as json] '[clojure.edn :as edn])
           (let [args     (vec *command-line-args*)
                 after    (fn [k] (second (drop-while #(not= k %) args)))
                 hooks    (for [m (get-in (json/parse-string (slurp (after "--settings")) true) [:hooks :PreToolUse])
                                :when (= "Bash" (:matcher m))
                                h (:hooks m)]
                            (:command h))
                 answers  (for [c (edn/read-string (after "--")) h hooks]
                            (let [r (p/shell {:in (json/generate-string {:tool_name "Bash" :tool_input {:command c}
                                                                         :cwd (System/getProperty "user.dir")})
                                              :out :string :err :string :continue true
                                              :env (dissoc (into {} (System/getenv)) "NIDO_CORE_LOCAL")}
                                             "sh" "-c" h)]
                              [(:exit r) (:err r)]))]
             (println (json/generate-string {:type "system" :subtype "init"}))
             (println (json/generate-string {:type "result" :subtype "success" :is_error false :stop_reason "end_turn"
                                             :result (pr-str (vec answers))})))))))

(deftest a-drains-slice-lands-in-a-turn-of-the-core-only-under-its-grant
  ;; The whole path a slice's landing takes to the gate: a unit's turn started by the core, with
  ;; the argv, the settings and the environment the Claude executor gives it, whose hook asks this
  ;; core over its socket what the workstream holds. Nothing is landed: the hook answers, and the
  ;; command is not run.
  (let [home (.getCanonicalPath (io/file (str "/tmp/nido-gate-" (System/nanoTime))))
        wt   (str home "/wt")
        stub (io/file home "claude")
        land "bb --config /n/bb.edn nido:workstream:pr:land"]
    (.mkdirs (io/file wt))
    (spit stub gated-claude)
    (.setExecutable stub true)
    (with-redefs [clutch/child-env (fn [& _] {"NIDO_HOME" home "NIDO_MACHINE" home})]
      (let [gate (with-redefs [pcore/nido-root (constantly home)
                               launch/inherited-enclosure inside-an-enclosure]
                   (release/commit-gate-hooks (System/getProperty "user.dir") nil))]
        (is (seq (:PreToolUse gate)) "the gate's own verb prints the hook the core puts on its runs")
        (with-core [{:keys [s w cmd!]} {:executors {:claude (claude/executor {:claude-bin (str stub) :hooks gate})}}]
          (let [f    (feed/create)
                srv  (api/serve! {:socket (str home "/core/core.sock")
                                  :submit #(writer/submit! w %) :open-session #(feed/session f s)})
                run! (fn [ws job & commands]
                       (cmd! ws {:command :start-job :job job :unit "slice"
                                 :spec {:executor :claude :cwd wt :instructions (pr-str (vec commands))}})
                       (is (await-until #(#{:completed :failed} (:status (turn-of s ws job))) patience-ms))
                       (let [t (turn-of s ws job)]
                         (is (= :completed (:status t)) (pr-str (:detail t)))
                         (edn/read-string (get-in t [:detail :summary]))))]
            (try
              (is (:events (cmd! "brian/ws-slice" {:command :create-workstream
                                                   :identity {:project :brian :created-at "2026-12-25T00:00:00Z"
                                                              :external-refs [{:adapter :github :id "o/r#7"}]}})))
              (doseq [ws ["brian/ws-slice" "brian/ws-other"]
                      c (sessions/ready {:command :open-unit :unit "slice" :project "brian" :goal "slice"} wt)]
                (cmd! ws c))
              (testing "with no grant the landing is refused, and the refusal says who grants it"
                (let [[[exit why] [own]] (run! "brian/ws-slice" "before" land (str land " :pr o/r#7"))]
                  (is (= [2 2] [exit own]))
                  (is (str/includes? why "Land button"))
                  (is (str/includes? why "nido:workstream:pr:land"))))
              ;; as `nido.coordinator.work`'s :grant! gives one for a drain on its standing permission
              (is (:events (cmd! "brian/ws-slice" {:command :give-grant :grant :merge :by "nido"})))
              (testing "under the grant nido gives a drain's slice the same command is admitted"
                (is (= [0 2 2] (map first (run! "brian/ws-slice" "under" land "gh pr merge 7 --squash" "bb nido:land")))
                    "and no other landing is")
                (is (= [0 0 2] (map first (run! "brian/ws-slice" "its-pr" (str land " :pr o/r#7")
                                                (str land " :pr \"o/r#7\"") (str land " :pr o/r#8"))))
                    "naming the pull request the slice records as its own, and none it does not"))
              (testing "another slice's turn is admitted nothing by it"
                (is (= [2] (map first (run! "brian/ws-other" "beside" land)))))
              (is (:events (cmd! "brian/ws-slice" {:command :spend-grant :grant :merge :by "nido"})))
              (testing "nor is this one's once the grant is spent"
                (is (= [2] (map first (run! "brian/ws-slice" "after" land)))))
              (finally (api/close! srv)))))))))

(deftest an-asked-job-ends-and-resumes-with-its-resolution
  (with-core [{:keys [s cmd!]} {}]
    (open! cmd!)
    (cmd! "ws" {:command :start-job :job "t" :unit "u"
                :spec (spec "echo '{:outcome :asked :call {:id \"c1\" :question \"which?\"}}'"
                            :on-resume "echo \"{:outcome :completed :detail {:resumed-with $RESOLUTION}}\"")})
    (is (await-until #(= :asked (:status (turn-of s "ws" "t"))) patience-ms))
    (is (= "which?" (get-in (turn-of s "ws" "t") [:call :question])))
    (cmd! "ws" {:command :answer-call :job "t" :answer "this"})
    (Thread/sleep 300)
    (is (nil? (:started-ms (launch/kept-record "ws/t" 2)))
        "a resolution alone starts nothing: no Attempt runs the Job until it is resumed")
    (cmd! "ws" {:command :resume-job :job "t"})
    (is (await-until #(= :completed (:status (turn-of s "ws" "t"))) patience-ms))
    (is (= {:resumed-with {:answered "this"}} (:detail (turn-of s "ws" "t"))))))

(deftest output-that-is-no-outcome-fails-the-job-and-leaves-its-actions-unknown
  (with-core [{:keys [s cmd!]} {}]
    (open! cmd!)
    (cmd! "ws" {:command :start-job :job "t" :unit "u" :spec (spec "echo 'I did some things'")})
    (is (await-until #(= :failed (:status (turn-of s "ws" "t"))) patience-ms))
    (is (= #{(d/attempt-unknown-key "t" 1)} (get-in (store/state s "ws") [:units "u" :unknowns])))
    (testing "and a report that is not one of the four outcomes is failed"
      (is (= :failed (:outcome (turn/parse-outcome {:outcome :finished}))))
      (is (= :failed (:outcome (turn/parse-outcome {:outcome :asked}))) "an ask without its call")
      (is (= :failed (:outcome (turn/parse-outcome "text")))))))

(deftest an-attempt-that-dies-says-why-on-the-job
  (with-core [{:keys [s cmd!]} {}]
    (open! cmd!)
    (cmd! "ws" {:command :start-job :job "t" :unit "u"
                :spec (spec "echo 'starting' >&2; echo 'oh no: Bun has crashed.' >&2; exit 134")})
    (is (await-until #(= :failed (:status (turn-of s "ws" "t"))) patience-ms))
    (is (= {:reason :ended-without-outcome :stderr "starting\noh no: Bun has crashed."}
           (:detail (turn-of s "ws" "t")))
        "the last it wrote to stderr is kept beside the reason"))
  (testing "one that wrote nothing there keeps the reason alone"
    (is (nil? (#'turn/stderr-tail nil)))
    (is (= 12 (count (str/split-lines (#'turn/stderr-tail (str/join "\n" (map #(str "line " %) (range 40)))))))
        "and a long one keeps its last lines")))

(deftest an-attempt-past-its-deadline-is-cancelled
  (with-core [{:keys [s cmd!]} {}]
    (open! cmd!)
    (cmd! "ws" {:command :start-job :job "t" :unit "u" :spec (spec "sleep 300" :deadline-ms 300)})
    (is (await-until #(= :cancelled (:status (turn-of s "ws" "t"))) patience-ms))
    (is (= {:reason :deadline} (:detail (turn-of s "ws" "t"))))))

(deftest an-attempt-is-told-when-its-deadline-ends-it
  (with-core [{:keys [s cmd!]} {}]
    (open! cmd!)
    (let [before (System/currentTimeMillis)]
      (cmd! "ws" {:command :start-job :job "t" :unit "u"
                  :spec (spec "echo \"{:outcome :completed :detail {:deadline $NIDO_CORE_DEADLINE}}\""
                              :deadline-ms 60000)})
      (is (await-until #(= :completed (:status (turn-of s "ws" "t"))) patience-ms))
      (is (<= (+ before 60000) (:deadline (:detail (turn-of s "ws" "t"))) (+ (System/currentTimeMillis) 60000))
          "the epoch millisecond its deadline falls at: its launch plus the spec's :deadline-ms"))))

(deftest a-hold-ends-the-attempt-through-the-launcher-only-after-its-commit
  (with-core [{:keys [s cmd!]} {}]
    (let [pid-f (io/file (temp-dir) "pid")]
      (open! cmd!)
      (cmd! "ws" {:command :start-job :job "t" :unit "u" :spec (spec (str "echo $$ > " pid-f "; sleep 300"))})
      (is (await-until #(pid-in pid-f) patience-ms))
      (let [pid (pid-in pid-f)]
        (is (alive? pid))
        (cmd! "ws" {:command :hold-unit :unit "u"})
        (is (await-until #(not (alive? pid)) patience-ms) "the Attempt is ended through the launcher")
        (Thread/sleep 300)
        (is (= {:status :cancelled :ended-by :takeover}
               (select-keys (turn-of s "ws" "t") [:status :ended-by]))
            "and what it reports afterwards is discarded")))))

(def settling-fake
  "`fake`, reading an Attempt as settled once the last line of its output is an outcome."
  (assoc fake :settled? (fn [{:keys [stdout]}] (some? (last-map stdout)))))

(deftest an-attempt-that-gave-its-final-answer-is-ended-with-whatever-it-left-running
  (with-core [{:keys [s cmd!]} {:executors {:fake settling-fake} :settle-ms 200 :check-ms 50}]
    (let [child-f (io/file (temp-dir) "child")]
      (open! cmd!)
      ;; The agent answers, and a watcher it started holds it open: it waits on the watcher.
      (cmd! "ws" {:command :start-job :job "t" :unit "u"
                  :spec (spec (str "sleep 300 & echo $! > " child-f "; "
                                   "echo '{:outcome :completed :detail {:summary \"done\"}}'; wait"))})
      (is (await-until #(= :completed (:status (turn-of s "ws" "t"))) patience-ms)
          "the executor ends it through the launcher and records the outcome its output carries")
      (is (= {:summary "done"} (:detail (turn-of s "ws" "t"))))
      (is (= {:kind :deciding} (d/activity (store/state s "ws")))
          "and the conductor is owed the Job's end")
      (let [child (pid-in child-f)]
        (is (await-until #(not (alive? child)) patience-ms) "the watcher it left is ended with its tree")))))

(def answer-fake
  "`fake` whose outcome is the last line of stdout that is an EDN map, whatever follows it, and
   which reads an Attempt settled once it has one: an agent whose answer stands while something it
   left keeps writing to its output."
  (let [outcome (fn [{:keys [stdout]}]
                  (last (filter map? (map #(try (edn/read-string %) (catch Exception _ nil))
                                          (str/split-lines (or stdout ""))))))]
    (assoc fake :outcome outcome :settled? (comp some? outcome))))

(deftest an-attempt-ends-at-its-final-answer-while-what-it-left-keeps-writing
  ;; A window run from the output's last change would stay open for as long as the writer writes: five
  ;; minutes and more, far past what is waited here. Ending an Attempt reads its Enclosure through
  ;; processes started one after another, which a loaded machine is slow to start.
  (with-core [{:keys [s cmd!]} {:executors {:fake answer-fake} :settle-ms 300 :check-ms 50}]
    (let [child-f (io/file (temp-dir) "child")]
      (open! cmd!)
      (cmd! "ws" {:command :start-job :job "t" :unit "u"
                  :spec (spec (str "(for i in $(seq 1 6000); do echo tick; sleep 0.05; done) & echo $! > " child-f "; "
                                   "echo '{:outcome :completed :detail {:summary \"done\"}}'; wait"))})
      (try
        (is (await-until #(= :completed (:status (turn-of s "ws" "t"))) patience-ms)
            "the window runs from the answer, not from the output's last change")
        (is (= {:summary "done"} (:detail (turn-of s "ws" "t"))))
        (is (await-until #(not (alive? (pid-in child-f))) patience-ms) "and the writer it left is ended with it")
        (finally
          (some-> (pid-in child-f) ProcessHandle/of (.orElse nil) .destroyForcibly))))))

(deftest an-attempt-still-working-is-not-ended
  (with-core [{:keys [s cmd!]} {:executors {:fake settling-fake} :settle-ms 200 :check-ms 50}]
    (open! cmd!)
    (let [dir (temp-dir) at-work (io/file dir "pid") go (io/file dir "go")]
      ;; it works until the test lets it answer, for two minutes at most
      (cmd! "ws" {:command :start-job :job "t" :unit "u"
                  :spec (spec (str "echo working; echo $$ > " at-work "; "
                                   "for i in $(seq 1 2400); do [ -e " go " ] && break; sleep 0.05; done; "
                                   "echo '{:outcome :completed}'"))})
      (is (await-until #(pid-in at-work) patience-ms))
      (Thread/sleep 600)
      (is (= :running (:status (turn-of s "ws" "t"))) "output that is no final answer is not settled")
      (spit go ""))
    (is (await-until #(= :completed (:status (turn-of s "ws" "t"))) patience-ms))))

;; ── the reaper ───────────────────────────────────────────────────────────────

(deftest a-job-whose-launcher-is-gone-is-failed-and-its-enclosure-ended
  (with-core [{:keys [s w cmd!]} {}]
    (let [pid-f (io/file (temp-dir) "pid")
          submitted (atom [])]
      (open! cmd!)
      (cmd! "ws" {:command :start-job :job "t" :unit "u" :spec (spec (str "echo $$ > " pid-f "; sleep 300"))})
      (is (await-until #(and (pid-in pid-f) (d/attempt-recorded? (turn-of s "ws" "t"))) patience-ms))
      (let [pid (pid-in pid-f)]
        ;; Read as a core whose Launcher is gone: its Job is failed, then its Enclosure ended.
        (rec/reap! {:states (fn [] {"ws" (store/state s "ws")})
                    :submit (fn [e]
                              (swap! submitted conj (:command e))
                              (writer/submit! w e))
                    :alive? (constantly false)})
        ;; This core still watches the Attempt, as none does when its Launcher is gone, and may
        ;; record the end first in words of its own: what the reaper submits is its own.
        (is (some (fn [c] (= [:record-outcome "t" :failed {:reason :launcher-gone}]
                             ((juxt :command :job :outcome :detail) c)))
                  @submitted)
            "the reaper fails the Job, saying its Launcher is gone")
        (is (await-until #(= :failed (:status (turn-of s "ws" "t"))) patience-ms))
        (is (await-until #(not (alive? pid)) patience-ms)
            "its Enclosure, whose owner has ended, is ended by the same pass")))))

(deftest a-reap-pass-ends-only-once-the-port-has-answered
  (let [ws (reduce (fn [st c] (let [[s' _ refused] (d/step st (assoc c :now 1))]
                                (assert (not refused) (pr-str refused)) s'))
                   d/empty-state
                   (concat (sessions/ready {:command :open-unit :unit "u" :project "p" :goal "g"} "/w")
                           [{:command :start-job :job "t" :unit "u" :spec (spec "x")}
                            {:command :admit-job :job "t"}
                            {:command :record-attempt :job "t" :attempt 1 :enclosure "e1"
                             :bound {:launcher {:pid 1 :host "h" :process-started 0}}}
                            {:command :record-outcome :job "t" :attempt 1 :outcome :completed}]))
        reads (atom [{:unavailable true :why "timed out"} {:live #{"e1" "someone-else"}}])
        ends  (atom [])
        answers (atom [{:ended false} {:ended true}])]
    (is (= "e1" (get-in ws [:jobs "t" :launch :enclosure])))
    (rec/reap! {:states (constantly {"ws" ws})
                :submit (fn [_] (throw (ex-info "nothing to fail" {})))
                :alive? (constantly true)
                :live (fn [] (let [[r] @reads] (swap! reads #(if (next %) (vec (rest %)) %)) r))
                :end! (fn [id] (swap! ends conj id)
                        (let [[a] @answers] (swap! answers #(if (next %) (vec (rest %)) %)) a))
                :retry-ms 10})
    (is (= [{:live #{"e1" "someone-else"}}] @reads) "an Unavailable reading was made again, never read as empty")
    (is (= ["e1" "e1"] @ends) "an end not confirmed was made again until it was")
    (testing "an Enclosure no record names is another's, and left alone"
      (is (not-any? #{"someone-else"} @ends)))
    (testing "a stopping reaper cuts the pass short instead"
      (let [calls (atom 0)]
        (rec/reap! {:states (constantly {"ws" ws}) :submit identity :alive? (constantly true)
                    :live (fn [] (swap! calls inc) {:unavailable true :why "down"})
                    :end! (fn [_] (throw (ex-info "never" {})))
                    :retry-ms 10 :stop? #(< 2 @calls)})
        (is (= 3 @calls))))))

(deftest an-attempt-a-core-before-the-factory-design-started-is-retired
  (with-core [{:keys [s cmd! root]} {}]
    (let [legacy (#'turn/legacy-run-dir (#'turn/job-dir root "ws" "t") 1)]
      (open! cmd!)
      ;; What the old runner left: its run directory, launched, with no Launcher awaiting it.
      (.mkdirs (io/file legacy))
      (spit (io/file legacy "launched") "1")
      ;; …and its pid, naming a process group long gone: only one shown gone is recorded failed
      (spit (io/file legacy "pid") "99999999")
      (cmd! "ws" {:command :start-job :job "t" :unit "u" :spec (spec "echo '{:outcome :completed}'")})
      (is (await-until #(= :failed (:status (turn-of s "ws" "t"))) patience-ms))
      (is (= {:reason :launcher-gone :legacy true} (:detail (turn-of s "ws" "t"))))
      (is (nil? (:started-ms (launch/kept-record "ws/t" 1))) "and nothing is started in its place"))))

(deftest a-legacy-attempt-whose-group-cannot-be-probed-is-left-for-the-next-pass
  (with-core [{:keys [s cmd! root]} {}]
    (let [legacy (#'turn/legacy-run-dir (#'turn/job-dir root "ws" "t") 1)
          call!  launch/call!
          kills  (atom [])]
      (open! cmd!)
      (.mkdirs (io/file legacy))
      (spit (io/file legacy "launched") "1")
      (spit (io/file legacy "pid") "4242")
      ;; a probe the host refuses (EPERM) exits nonzero while the group may live: it proves
      ;; nothing gone, so the Attempt is neither killed-and-assumed nor recorded failed
      (with-redefs [launch/call! (fn [argv opts]
                                   (if (= "kill" (first argv))
                                     (do (swap! kills conj argv)
                                         {:exit 1 :out "" :err "kill: -4242: Operation not permitted"})
                                     (call! argv opts)))]
        (cmd! "ws" {:command :start-job :job "t" :unit "u" :spec (spec "echo '{:outcome :completed}'")})
        (is (await-until #(seq @kills) patience-ms) "its group was probed")
        (Thread/sleep 500)
        (is (not= :failed (:status (turn-of s "ws" "t")))
            "an unanswered probe leaves the Attempt running, for the next pass")
        (is (not-any? #(= "-KILL" (second %)) @kills)
            "a probe that answered nothing is no reason to read the group gone")))))

;; ── a Session's service Jobs ────────────────────────────────────────────────

(def ^:private session-k "session:p/inst")

(defn- session-with-service
  "A Session's stream whose service Job `pg` was opened at 1000 and its Attempt recorded in
   Enclosure e-pg at `recorded-at`, then `more` applied."
  [recorded-at & more]
  (reduce (fn [st c] (let [[s' _ refused] (d/step st c)] (assert (not refused) (pr-str c refused)) s'))
          d/empty-state
          (concat [{:command :open-session :session {:id session-k :project "p" :instance-id "inst"}}
                   {:command :open-job :job "pg" :type :service/pg :owner {:kind :session :id session-k}
                    :spec {} :now 1000}
                   {:command :record-attempt :job "pg" :attempt 1 :enclosure "e-pg"
                    :bound {:session session-k} :now recorded-at}]
                  more)))

(defn- reap-service! [st opts]
  (let [submitted (atom []) ends (atom [])]
    (rec/reap! (merge {:states (constantly {session-k st})
                       :submit #(do (swap! submitted conj (:command %)) nil)
                       :end! (fn [id] (swap! ends conj id) {:ended true})
                       :sample (constantly nil)
                       :members (constantly {:members [4242]})
                       :retry-ms 10 :now (constantly 2000)}
                      opts))
    {:submitted @submitted :ends @ends}))

(deftest a-sessions-down-ends-its-service-jobs-enclosure-then-records-it-succeeded
  (let [{:keys [submitted ends]}
        (reap-service! (session-with-service 1001 {:command :commit-session-down :now 1500})
                       {:live (constantly {:live #{"e-pg"}})})]
    (is (= ["e-pg"] ends) "its Enclosure is ended, whatever it still holds")
    (is (= [{:command :record-outcome :job "pg" :attempt 1 :outcome :completed
             :detail {:reason :session-down} :measured {:tokens {}}}]
           submitted)
        "and only then is the Job recorded, :completed — succeeded")))

(deftest a-down-before-the-job-was-opened-ends-nothing
  ;; A down of the Session's previous bring-up is not this Job's.
  (let [st (reduce (fn [st c] (first (d/step st c)))
                   d/empty-state
                   [{:command :open-session :session {:id session-k :project "p" :instance-id "inst"}}
                    {:command :commit-session-down :now 900}
                    {:command :open-job :job "pg" :type :service/pg :owner {:kind :session :id session-k}
                     :spec {} :now 1000}
                    {:command :record-attempt :job "pg" :attempt 1 :enclosure "e-pg"
                     :bound {:session session-k} :now 1001}])
        {:keys [submitted ends]} (reap-service! st {:live (constantly {:live #{"e-pg"}})})]
    (is (= [] ends))
    (is (= [] submitted))))

(deftest a-service-whose-process-is-gone-while-its-session-is-up-is-failed
  (testing "with the exit its wrapper kept"
    (let [{:keys [submitted ends]}
          (reap-service! (session-with-service 1001)
                         {:live (constantly {:live #{}}) :members (constantly {:members []})
                          :exit-of (fn [k job n] (is (= [session-k "pg" 1] [k job n])) {:exit 3})})]
      (is (= [] ends))
      (is (= [{:command :record-outcome :job "pg" :attempt 1 :outcome :failed
               :detail {:reason :service-exited} :exit {:code 3} :measured {:tokens {}}}]
             submitted))))
  (testing "with none, gone with no exit written, once its start is past the grace"
    (is (= [{:unrecorded true}]
           (map :exit (:submitted (reap-service! (session-with-service 1001)
                                                 {:live (constantly {:live #{}}) :members (constantly {:members []})
                                                  :start-grace-ms 500
                                                  :exit-of (constantly {:unrecorded true})}))))))
  (testing "a start not yet past the grace is still starting"
    (is (= [] (:submitted (reap-service! (session-with-service 1900)
                                         {:live (constantly {:live #{}}) :members (constantly {:members []})
                                                  :start-grace-ms 500
                                          :exit-of (constantly {:unrecorded true})})))))
  (testing "an Enclosure the driver still lists live that holds no process is failed by its members"
    ;; [reap-converges]: listed live is no answer; its members, read again while Unavailable, are.
    (let [reads (atom [{:unavailable true :why "systemctl did not answer"} {:members []}])
          {:keys [submitted ends]}
          (reap-service! (session-with-service 1001)
                         {:live (constantly {:live #{"e-pg"}})
                          :members (fn [id] (is (= "e-pg" id)) (let [r (first @reads)] (swap! reads #(vec (rest %))) r))
                          :exit-of (constantly {:exit 3})})]
      (is (empty? @reads) "the Unavailable reading is made again within the pass")
      (is (= [] ends))
      (is (= [{:command :record-outcome :job "pg" :attempt 1 :outcome :failed
               :detail {:reason :service-exited} :exit {:code 3} :measured {:tokens {}}}]
             submitted))))
  (testing "an Enclosure missing from the listing is read through its members, not assumed empty"
    ;; [reap-converges]: a listing that raced is no answer either.
    (is (= [] (:submitted (reap-service! (session-with-service 1001)
                                         {:live (constantly {:live #{}})
                                          :members (constantly {:members [4242]})
                                          :exit-of (constantly {:exit 3})})))
        "its members still hold a process: left alone")
    (let [reads (atom [{:unavailable true :why "systemctl did not answer"} {:members []}])]
      (is (= [:failed]
             (map :outcome (:submitted (reap-service! (session-with-service 1001)
                                                      {:live (constantly {:live #{}})
                                                       :members (fn [_] (let [r (first @reads)] (swap! reads #(vec (rest %))) r))
                                                       :exit-of (constantly {:exit 3})})))))
      (is (empty? @reads) "Unavailable is read again, never taken for empty")))
  (testing "a members reading that never answers commits nothing"
    (let [stop (atom 0)]
      (is (= [] (:submitted (reap-service! (session-with-service 1001)
                                           {:live (constantly {:live #{"e-pg"}})
                                            :members (constantly {:unavailable true :why "no"})
                                            :stop? #(< 3 (swap! stop inc))
                                            :exit-of (constantly {:exit 3})}))))))
  (testing "a service that runs, its Session up, is left alone"
    (is (= {:submitted [] :ends []}
           (reap-service! (session-with-service 1001) {:live (constantly {:live #{"e-pg"}})})))))

(deftest a-service-job-ends-with-its-real-process
  (with-core [{:keys [s w cmd!]} {}]
    (let [enc (launch/start-service! {:id "x" :attempt 1 :argv ["true"]} {:id "none"})]
      (is (false? (:started enc)) "no recorder bound: nothing starts unrecorded"))
    (cmd! session-k {:command :open-session :session {:id session-k :project "p" :instance-id "inst"}})
    (cmd! session-k {:command :open-job :job "pg" :type :service/pg :owner {:kind :session :id session-k} :spec {}})
    (let [go   (java.io.File/createTempFile "service-go" "")
          _    (.delete go)
          encl (nido.platform.enclosure/make {:kind :session :id session-k} :session {})
          st   (binding [launch/*recorder*
                         {:attempt (fn [{:keys [attempt enclosure bound]}]
                                     (let [o (cmd! session-k {:command :record-attempt :job "pg" :attempt attempt
                                                              :enclosure enclosure :bound bound})]
                                       {:recorded :committed :committed-at (:at (first (:events o)))}))}]
                 (launch/start-service! {:id (str session-k "/pg") :attempt 1 :argv ["sh" "-c" (str "while [ ! -e '" go "' ]; do sleep 0.05; done; exit 7")]
                                         :session session-k}
                                        encl))
          reap (fn [] (rec/reap! {:states (fn [] {session-k (store/state s session-k)})
                                  :submit #(writer/submit! w %) :retry-ms 50}))]
      (is (:started st))
      (reap)
      (is (= :running (:status (turn-of s session-k "pg"))) "running while its process runs")
      (spit go "")
      (is (await-until #(= {:exit 7} (launch/exit-of (str "attempt:1:" session-k "/pg"))) patience-ms))
      (reap)
      (is (= :failed (get-in (turn-of s session-k "pg") [:machine :state])))
      (is (= {:code 7} (get-in (turn-of s session-k "pg") [:machine :attempts 0 :exit]))
          "it is failed with the exit its process ended with"))))

;; ── the Claude adapter ───────────────────────────────────────────────────────

(defn- write-out! [rdir & events]
  (.mkdirs (io/file rdir))
  (spit (io/file rdir "out") (str/join "\n" (map json/write-str events))))

(defn- out-of
  "What an executor reads of Attempt directory `rdir`: the directory, and the stdout written there."
  [rdir]
  {:dir rdir :stdout (slurp (io/file rdir "out"))})

(deftest claude-output-is-parsed-at-the-port
  (let [{:keys [outcome launch]} (claude/executor {:claude-bin "claude" :bb-bin "bb" :src "/src"})
        rdir (str (temp-dir) "/run-1")]
    (testing "a deferred ask is the outcome asked, carrying the call"
      (write-out! rdir {:type "system" :subtype "init"}
                  {:type "result" :subtype "success" :is_error false :stop_reason "tool_deferred"
                   :deferred_tool_use {:id "toolu_1" :name "mcp__nido__ask"
                                       :input {:question "SQLite or Postgres?" :explored "x" :options ["a" "b"] :recommendation "a"}}})
      (is (= {:outcome :asked :call {:id "toolu_1" :question "SQLite or Postgres?" :explored "x" :options ["a" "b"] :recommendation "a"}}
             (outcome (out-of rdir)))))
    (testing "a finished run"
      (write-out! rdir {:type "result" :subtype "success" :is_error false :stop_reason "end_turn" :result "done"})
      (is (= {:outcome :completed :detail {:summary "done"}} (outcome (out-of rdir)))))
    (testing "an error, another deferred tool, and no result at all"
      (write-out! rdir {:type "result" :subtype "error_max_turns" :is_error true :result "too long"})
      (is (= :failed (:outcome (outcome (out-of rdir)))))
      (write-out! rdir {:type "result" :subtype "success" :stop_reason "tool_deferred" :deferred_tool_use {:name "Bash"}})
      (is (= {:outcome :failed :detail {:reason :deferred-another-tool :tool "Bash"}} (outcome (out-of rdir))))
      (write-out! rdir {:type "assistant"})
      (is (nil? (outcome (out-of rdir))) "no outcome: the runner records it failed with its actions unknown"))
    (testing "a first run records a session; a later one resumes it without a prompt"
      (let [tdir (temp-dir)
            l1 (launch {:job-dir tdir :dir (str tdir "/run-1") :attempt 1 :spec {:instructions "do it"}})
            sid (get (:files l1) (str tdir "/claude-session-id"))
            _ (spit (str tdir "/claude-session-id") sid)
            l2 (launch {:job-dir tdir :dir (str tdir "/run-2") :attempt 2 :spec {:instructions "do it"}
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
        l (launch {:job-dir tdir :dir (str tdir "/run-1") :attempt 1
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
      (let [l (launch {:job-dir tdir :dir (str tdir "/run-1") :attempt 1 :spec {:instructions "x"}})]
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
                       :questions [{:question "A?" :options [{:option "a" :consequence "A."}]}
                                   {:question "The review loop stopped.\nB?" :options [{:option "b" :consequence "B."}]}]})]
        (is (= "deny" (:permissionDecision h)))
        (is (str/includes? (:permissionDecisionReason h) "`questions` entry 2"))
        (is (not (str/includes? (:permissionDecisionReason h) "entry 1")))))
    (testing "a question with no '?' is denied"
      (is (= "deny" (:permissionDecision (decide {:question "Pick one" :explored "x"})))))
    (testing "a well-formed ask with no recommendation is deferred"
      (is (= "defer" (:permissionDecision (decide {:question "Go?" :explored "x" :options [{:option "y" :consequence "Y."}]})))))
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
    (is (not (claude/settled? (out-of rdir))) "mid-response")
    (write-out! rdir {:type "system" :subtype "init"} (bg "b1") result)
    (is (claude/settled? (out-of rdir)) "answered, with a watcher it never said it waits for")
    (write-out! rdir {:type "system" :subtype "init"} (bg "b1") result {:type "system" :subtype "init"} {:type "assistant"})
    (is (not (claude/settled? (out-of rdir))) "woken again: working")
    (write-out! rdir (bg "b1") result {:type "system" :subtype "task_updated"} {:type "rate_limit_event"})
    (is (claude/settled? (out-of rdir)) "bookkeeping after the answer is not work")
    (spit (io/file rdir "awaited.edn") (pr-str ["b1"]))
    (is (not (claude/settled? (out-of rdir))) "waiting on what it said it waits for")
    (write-out! rdir (bg "b1" "b2") result)
    (is (not (claude/settled? (out-of rdir))) "held by what it awaits, whatever else runs beside it")
    (write-out! rdir (bg "b2") result)
    (is (claude/settled? (out-of rdir)) "but not by one it never said so of")
    (write-out! rdir (bg) result)
    (is (claude/settled? (out-of rdir)) "nothing running: answered")
    (testing "every run hooks Stop and pins claude's own wait ceiling"
      (let [{:keys [launch]} (claude/executor {:src "/src" :bb-bin "bb"})
            tdir (temp-dir)
            l (launch {:job-dir tdir :dir (str tdir "/run-1") :attempt 1 :spec {:instructions "x"}})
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

(deftest a-reconciler-converges-on-events
  (let [seen (atom [])
        r (rec/start {:converge #(swap! seen into %)})]
    (rec/event! r :merged)
    (rec/event! r :exited)
    (rec/stop! r)
    (is (= [:merged :exited] @seen))))

