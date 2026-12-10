(ns nido.coordinator.agent-test
  "The one-shot call seam: launch! runs whatever the named agent's adapter says, under the budget,
   and answers the adapter's report. The command lines themselves are the adapters' (see
   nido.executor.claude-test, nido.executor.codex-test)."
  (:require
   [babashka.fs :as fs]
   [babashka.process :as p]
   [cheshire.core :as json]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing use-fixtures]]
   [nido.platform.admission :as admission]
   [nido.platform.clutch :as clutch]
   [nido.platform.core :as core]
   [nido.coordinator.agent :as agent]
   [nido.coordinator.record.activity :as activity]
   [nido.coordinator.record.records :as records]
   [nido.coordinator.record.state :as cstate]
   [nido.core.client :as client]
   [nido.executor.registry :as registry]))

(def ^:private unset
  "The launcher's seams as nothing binds them — read at load, outside every fixture."
  {:drain-ms agent/*drain-ms* :kill-grace-ms agent/*kill-grace-ms* :admit agent/*admit*})

(use-fixtures :each
  ;; The scripted agents here need no admission, and the waits these tests check are bounded, not
  ;; how long the bounds are — so a launch starts no wrapper process, and the drain and the kill
  ;; grace are short. `launch!-captures-session-id-and-answers` runs through the real wrapper.
  (fn [t] (binding [agent/*admit* identity agent/*drain-ms* 1000 agent/*kill-grace-ms* 500] (t))))

(deftest the-timing-seams-default-to-what-they-were
  (is (= 10000 (:drain-ms unset)) "a 10000ms drain")
  (is (= 10000 (:kill-grace-ms unset)) "a 10000ms kill grace")
  (with-redefs [admission/wrap-command (fn [kind argv] (into [(str kind)] argv))]
    (is (= [":agent-run" "x"] ((:admit unset) ["x"])) "the admission wrapper of an :agent-run")))

(def fake-claude
  (str (fs/canonicalize "resources/test/fake-claude/claude")))

(defmacro with-home
  "Run `body` with the nido root at a fresh temp dir bound to `tmp`, the run `run-id`'s dir made."
  [[tmp run-id] & body]
  `(let [~tmp (fs/create-temp-dir)]
     (try
       (with-redefs [core/nido-root (constantly (str ~tmp))]
         (fs/create-dirs (cstate/run-dir ~run-id))
         ~@body)
       (finally (fs/delete-tree ~tmp)))))

(defn- call [tmp run-id & {:as more}]
  (merge {:run-id run-id :cwd (str tmp) :first-message "/x" :bin fake-claude :budget "5m"} more))

(defn- script
  "An executable shell script in `dir` running `body`."
  [dir body]
  (let [f (str (fs/path dir (str "bin-" (random-uuid))))]
    (spit f (str "#!/bin/sh\n" body "\n"))
    (p/shell "chmod" "+x" f)
    f))

;; ── the registry's answers, passed on ───────────────────────────────────────

(deftest the-registry-s-policy-is-passed-on-unchanged
  (is (= (registry/agents) (agent/agents)))
  (is (= (registry/default-agent) (agent/default-agent)))
  (is (= (registry/stand-in :codex) (agent/stand-in :codex)))
  (is (nil? (agent/stand-in :claude)))
  (is (= (registry/executes? :codex) (agent/executes? :codex)))
  (is (false? (agent/executes? nil))))

;; ── a call, run ─────────────────────────────────────────────────────────────

(deftest launch!-returns-the-given-session-id
  (with-home [tmp "r1"]
    (let [r (agent/launch! (call tmp "r1" :session-id "preset-id"
                                 :env {"FAKE_CLAUDE_SESSION_ID" "ignored-emitted-id"}))]
      (is (= "preset-id" (:session-id r)) "a pre-generated handle is returned, not the emitted one"))))

(deftest launch!-captures-session-id-and-answers
  (with-home [tmp "r1"]
    (let [r (binding [agent/*admit* (:admit unset)]
              ;; its wrapper waits on records of its own, not the host's
              (agent/launch! (call tmp "r1" :env {"FAKE_CLAUDE_SESSION_ID" "session-xyz"
                                                  "NIDO_ADMISSION_ROOT" (str (fs/path tmp "admission"))})))]
      (is (= :answered (:status r)))
      (is (= :claude (:agent r)) "a call naming no agent runs on the one a turn runs on by default")
      (is (= 0 (:exit-code r)))
      (is (= "session-xyz" (:session-id r)))
      (is (fs/exists? (cstate/run-agent-log "r1")) "agent.log captured the stream"))))

(deftest launch!-surfaces-result-event-fields
  (with-home [tmp "r1"]
    (let [worked (agent/launch! (call tmp "r1" :env {"FAKE_CLAUDE_NUM_TURNS" "4"}))]
      (is (= 4 (:num-turns worked)))
      (is (false? (:result-error? worked))))
    (let [no-op (agent/launch! (call tmp "r1" :env {"FAKE_CLAUDE_NUM_TURNS" "0"
                                                    "FAKE_CLAUDE_RESULT_TEXT" "Unknown command: /triage-bug"}))]
      (is (= 0 (:num-turns no-op)) "zero turns surfaced for a no-op exit")
      (is (= "Unknown command: /triage-bug" (:result-text no-op))))))

(deftest launch!-records-non-zero-exit-as-failed
  (with-home [tmp "r1"]
    (let [r (agent/launch! (call tmp "r1" :env {"FAKE_CLAUDE_EXIT_CODE" "7"}))]
      (is (= 7 (:exit-code r)))
      (is (= :failed (:status r)))
      (is (string? (:why r))))))

(deftest a-stream-a-leftover-command-holds-open-does-not-hold-the-call
  ;; The agent answers and exits, but a command it started still holds its stdout: the call
  ;; answers once the drain's bound passes, not when that command ends.
  (with-home [tmp "r1"]
    (let [bin (script tmp (str "cat >/dev/null\n"
                               "echo '{\"type\":\"result\",\"subtype\":\"success\",\"num_turns\":2,\"result\":\"ok\"}'\n"
                               "sleep 60 &"))
          t0  (System/currentTimeMillis)
          r   (agent/launch! (call tmp "r1" :bin bin))]
      (is (= :answered (:status r)))
      (is (< (- (System/currentTimeMillis) t0) 30000) "bounded after the agent exits"))))

(deftest a-call-is-read-from-its-own-output-not-the-log-before-it
  ;; Calls of one run share its agent.log; a call that ends with no result must not answer with
  ;; an earlier call's.
  (with-home [tmp "r1"]
    (let [first-call (agent/launch! (call tmp "r1" :env {"FAKE_CLAUDE_NUM_TURNS" "4"
                                                         "FAKE_CLAUDE_RESULT_TEXT" "earlier"}))
          bin        (script tmp "cat >/dev/null; echo died mid-turn; exit 1")
          later      (agent/launch! (call tmp "r1" :bin bin))]
      (is (= 4 (:num-turns first-call)))
      (is (nil? (:num-turns later)) "no result arrived in this call")
      (is (nil? (:result-text later)))
      (is (= "died mid-turn" (:last-line later)))
      (is (str/includes? (slurp (cstate/run-agent-log "r1")) "earlier") "the log keeps both calls"))))

(deftest launch!-times-out-and-sigterms
  (with-home [tmp "r1"]
    (let [t0 (System/currentTimeMillis)
          r  (agent/launch! (call tmp "r1" :budget "1s" :env {"FAKE_CLAUDE_HANG_MS" "10000"}))
          elapsed (- (System/currentTimeMillis) t0)]
      (is (true? (:timed-out? r)))
      (is (= :timed-out (:status r)))
      (is (< elapsed 12000) (str "took " elapsed "ms")))))

(deftest launch!-does-not-time-out-inside-its-budget
  (with-home [tmp "r1"]
    (is (false? (:timed-out? (agent/launch! (call tmp "r1")))))))

(deftest launch!-refuses-an-undeclared-or-unreadable-budget
  ;; The refusal has to happen BEFORE the spawn: parsed beside the timer it arms, it would throw
  ;; with the agent already running and nothing left to stop it.
  (doseq [[label b reason] [["absent"     nil          :budget-undeclared]
                            ["blank"      ""           :budget-undeclared]
                            ["wrong unit" "1w"         :budget-unreadable]
                            ["prose"      "30 minutes" :budget-unreadable]]]
    (let [e (try (agent/parse-budget-ms b) nil
                 (catch clojure.lang.ExceptionInfo e e))]
      (is (some? e) (str label " must be refused"))
      (is (= reason (:reason (ex-data e))) label)
      (is (seq (:hint (ex-data e))) (str label " must say what to do"))))
  (is (= 28800000 (agent/parse-budget-ms "8h")))
  (is (= 1000 (agent/parse-budget-ms "1s")))
  (with-home [tmp "r1"]
    (let [marker (str (fs/path tmp "spawned"))]
      (is (thrown? clojure.lang.ExceptionInfo
                   (agent/launch! (call tmp "r1" :budget nil :bin (script tmp (str "touch " marker))))))
      (is (not (fs/exists? marker)) "nothing was spawned"))))

(deftest a-budget-is-cut-to-the-deadline
  (binding [agent/*deadline-ms* (+ (System/currentTimeMillis) 60000)]
    (is (<= 55000 (agent/capped-budget-ms 3600000) 60000)))
  (binding [agent/*deadline-ms* (- (System/currentTimeMillis) 1)]
    (is (zero? (agent/capped-budget-ms 3600000))))
  (is (= 5 (agent/capped-budget-ms 5)) "no deadline bound: the budget itself"))

(deftest launch!-redirects-stderr-to-err-file-when-given
  (with-home [tmp "r-err"]
    (let [err-path (str (fs/path tmp "agent.err.log"))]
      (agent/launch! (call tmp "r-err" :bin (script tmp "echo oops >&2; echo '{\"type\":\"result\",\"subtype\":\"success\",\"is_error\":false,\"result\":\"x\"}'")
                           :err-file err-path))
      (is (= "oops\n" (slurp err-path)) "stderr is captured to the given file")
      (is (not (str/includes? (slurp (cstate/run-agent-log "r-err")) "oops")) "and not into the log"))))

(deftest launch!-merges-stderr-into-the-log-when-no-err-file-is-named
  (with-home [tmp "r-err"]
    (agent/launch! (call tmp "r-err" :bin (script tmp "echo oops >&2")))
    (is (str/includes? (slurp (cstate/run-agent-log "r-err")) "oops")
        "a vendor's refusal printed on stderr is where its adapter reads it")))

(deftest launch!-writes-its-transcript-to-out-file-when-given
  (with-home [tmp "r-out"]
    (let [out-path (str (fs/path tmp "fix-lower-round-1.log"))
          r        (agent/launch! (call tmp "r-out" :env {"FAKE_CLAUDE_SESSION_ID" "s-out"}
                                        :out-file out-path))]
      (is (str/includes? (slurp out-path) "\"subtype\":\"init\""))
      (is (not (fs/exists? (cstate/run-agent-log "r-out")))
          "and nothing goes to the run's shared log")
      (is (= "s-out" (:session-id r)) "the report is read from the named file")
      (is (= out-path (:log-path r))))))

(deftest a-call-outside-any-run-names-its-log
  (let [tmp (fs/create-temp-dir)]
    (try
      (is (thrown? clojure.lang.ExceptionInfo
                   (agent/launch! {:cwd (str tmp) :first-message "/x" :bin fake-claude :budget "5m"}))
          "no run and no log: nowhere to read its report from")
      (let [log (str (fs/path tmp "judge.log"))
            r   (agent/launch! {:cwd (str tmp) :first-message "/x" :bin fake-claude :budget "5m"
                                :out-file log})]
        (is (= :answered (:status r)))
        (is (fs/exists? log)))
      (finally (fs/delete-tree tmp)))))

(deftest launch!-runs-the-agent-on-the-model-it-was-given
  (with-home [tmp "r-model"]
    (let [argv-of (fn [more]
                    (let [f (str (fs/path tmp (str (random-uuid) ".argv")))]
                      (agent/launch! (merge (call tmp "r-model" :env {"FAKE_CLAUDE_ARGV_FILE" f}) more))
                      (str/split-lines (slurp f))))]
      (is (= ["--model" "opus"] (->> (argv-of {:model "opus"}) (drop-while #(not= % "--model")) (take 2))))
      (is (not (some #{"--model"} (argv-of {}))) "naming no model leaves the CLI's choice alone"))))

(deftest a-headless-agent-runs-everything-in-the-foreground-whatever-the-caller-asks
  (with-home [tmp "r1"]
    (let [env-file (str (fs/path tmp "env"))]
      (agent/launch! (call tmp "r1" :env {"FAKE_CLAUDE_ENV_FILE" env-file
                                          "CLAUDE_CODE_DISABLE_BACKGROUND_TASKS" "0"
                                          "CLAUDE_CODE_PRINT_BG_WAIT_CEILING_MS" "600000"
                                          "CLAUDECODE" "1"}))
      (let [lines (set (str/split-lines (slurp env-file)))]
        (is (contains? lines "CLAUDE_CODE_DISABLE_BACKGROUND_TASKS=1") "whatever :env said")
        (is (contains? lines "CLAUDE_CODE_DISABLE_CRON=1"))
        (is (contains? lines "CLAUDE_CODE_PRINT_BG_WAIT_CEILING_MS=0"))
        (is (not-any? #(str/starts-with? % "CLAUDECODE=") lines) "an adapter's nil removes a variable")
        (is (contains? lines (str "FAKE_CLAUDE_ENV_FILE=" env-file))
            "and the caller's other variables still reach the child")))))

(deftest launch!-surfaces-the-usage-limit-that-rejected-it
  (with-home [tmp "r1"]
    (let [r (agent/launch! (call tmp "r1" :env {"FAKE_CLAUDE_EXIT_CODE" "1"
                                                "FAKE_CLAUDE_RATE_LIMIT_STATUS" "rejected"}))]
      (is (= :unavailable (:status r)))
      (is (= "five_hour" (-> r :usage-limit :type)))
      (is (= :usage-limit (-> r :unavailable :signal))))
    (is (nil? (:usage-limit (agent/launch! (call tmp "r1" :env {"FAKE_CLAUDE_RATE_LIMIT_STATUS" "allowed"})))))))

(deftest an-answered-schema-call-keeps-its-answer-at-out-path
  (with-home [tmp "r1"]
    (let [out  (str (fs/path tmp "out.json"))
          ev   (json/generate-string {:type "result" :subtype "success" :is_error false :result ""
                                      :structured_output {:findings []}})
          r    (agent/launch! (call tmp "r1" :schema "{}" :out-path out
                                    :bin (script tmp (str "echo '" ev "'"))))]
      (is (= :answered (:status r)))
      (is (= {:findings []} (json/parse-string (slurp out) true))))
    (testing "a schema call that ended in prose answered nothing the schema asked for"
      (let [out (str (fs/path tmp "out2.json"))
            r   (agent/launch! (call tmp "r1" :schema "{}" :out-path out))]
        (is (= :failed (:status r)))
        (is (not (fs/exists? out)))))))

(deftest a-call-whose-output-cannot-be-kept-is-failed-not-thrown
  (with-home [tmp "r1"]
    (testing "a log that cannot be written"
      (let [log (str (fs/create-dirs (fs/path tmp "a-dir.log")))
            r   (agent/launch! (call tmp "r1" :out-file log))]
        (is (= :failed (:status r)))
        (is (string? (:why r)))))
    (testing "an answer that cannot be kept"
      (let [out (str (fs/path tmp "no-such-dir" "out.json"))
            ev  (json/generate-string {:type "result" :subtype "success" :is_error false :result ""
                                       :structured_output {:findings []}})
            r   (agent/launch! (call tmp "r1" :schema "{}" :out-path out
                                     :bin (script tmp (str "echo '" ev "'"))))]
        (is (= :failed (:status r)))
        (is (str/includes? (:why r) "could not keep its answer"))))))

(deftest a-failed-call-leaves-no-earlier-answer-behind
  (with-home [tmp "r1"]
    (let [out (str (fs/path tmp "out.json"))]
      (spit out "{\"findings\": [\"an earlier call's\"]}")
      (let [r (agent/launch! (call tmp "r1" :schema "{}" :out-path out
                                   :env {"FAKE_CLAUDE_EXIT_CODE" "7"}))]
        (is (= :failed (:status r)))
        (is (not (fs/exists? out)) "the earlier answer is cleared before the call starts")))))

(deftest a-fresh-log-holds-only-this-call
  (with-home [tmp "r1"]
    (let [log (str (fs/path tmp "l.log"))]
      (spit log "an earlier call's line\n")
      (agent/launch! (call tmp "r1" :out-file log :fresh-log? true))
      (is (not (str/includes? (slurp log) "an earlier call's line"))))))

(deftest a-call-its-agent-cannot-make-is-failed-without-a-spawn
  (with-home [tmp "r1"]
    (let [marker (str (fs/path tmp "spawned"))
          r (agent/launch! (call tmp "r1" :agent :codex :tools :full
                                 :bin (script tmp (str "touch " marker))))]
      (is (= :failed (:status r)))
      (is (str/includes? (:why r) "read-only"))
      (is (not (fs/exists? marker))))))

(deftest a-call-whose-agent-will-not-start-is-failed-not-thrown
  ;; Unplaced: a placed agent is exec'd by systemd-run, which reports a missing binary in its own
  ;; words. Placement is nido.platform.every-placement-resolves-test's subject.
  (with-redefs [nido.platform.process/place (fn [_ _ _] [])]
  (with-home [tmp "r1"]
    (let [r (agent/launch! (call tmp "r1" :bin (str tmp "/no-such-binary")))]
      (is (= :failed (:status r)) "under a run, the lock wrapper's exec fails and says so in the log")
      (is (str/includes? (:why r) "No such file")))
    (let [r (agent/launch! (-> (call tmp "r1" :bin (str tmp "/no-such-binary") :out-file (str tmp "/l.log"))
                               (dissoc :run-id)))]
      (is (= :failed (:status r)))
      (is (str/includes? (:why r) "could not start"))))))

(deftest an-unknown-agent-is-refused
  (with-home [tmp "r1"]
    (is (= :unknown-agent (:reason (ex-data (try (agent/launch! (call tmp "r1" :agent :nobody)) nil
                                                 (catch clojure.lang.ExceptionInfo e e))))))))

;; ── a degenerate stream ─────────────────────────────────────────────────────

(defn- copied
  "`copy-stream!` over `s` with `degenerate`: [what it answered, what it wrote]."
  [s degenerate]
  (let [f (str (fs/create-temp-file))]
    [(#'agent/copy-stream! (java.io.StringReader. s) f identity degenerate (atom false)) (slurp f)]))

(deftest the-copier-stops-where-the-watch-trips
  (let [watch (fn [l] (cond (> (count l) (* 4 1024 1024)) :line-cap
                            (re-find #"\s{65537}" l) :whitespace-run))
        [why out] (copied (str "codex\n{\"findings\": []}" (apply str (repeat 200000 \space)) "}") watch)]
    (is (= :whitespace-run why))
    (is (< (count out) 140000) "cut near where it tripped, not copied whole"))
  (is (= :whitespace-run (first (copied (apply str (repeat 70000 "\n")) #(when (re-find #"\s{65537}" %) :whitespace-run))))
      "blank lines run on into one whitespace run")
  (is (= [nil "a\nb\nc"] (copied "a\nb\nc" (constantly nil))) "an ordinary stream is copied whole")
  (is (= [nil "a\n"] (copied "a\n" nil)) "with no watch, nothing is asked")
  (let [asked (atom [])]
    (copied "abc\n" #(do (swap! asked conj %) nil))
    (is (= ["abc"] @asked) "a completed line is asked about once, not doubled")))

(deftest a-running-codex-that-runs-to-whitespace-is-stopped
  ;; Through the real pipe: the watch, not the budget, ends a reply that never stops.
  (let [dir (fs/create-temp-dir)
        log (str (fs/path dir "l.log"))
        bin (script dir "cat >/dev/null; printf 'exec\\nrg x\\n'; yes ' ' | tr -d '\\n'")
        t0  (System/currentTimeMillis)
        r   (agent/launch! {:agent :codex :tools :read-only :cwd (str dir) :first-message "p"
                            :bin bin :budget "60s" :out-file log})]
    (is (= :unavailable (:status r)))
    (is (= :degenerate-output (-> r :unavailable :signal)))
    (is (not (:timed-out? r)))
    (is (< (- (System/currentTimeMillis) t0) 30000) "stopped by its stream, long before its budget")
    (is (re-find #"^exec \d{4}-\d\d-\d\dT\d\d:\d\d:\d\dZ\nrg x\n" (slurp log))
        "the adapter keeps each line: the exec header carries the time it was seen")))

;; ── :idle — a stream gone silent ───────────────────────────────────────────

(deftest a-call-silent-past-its-idle-is-stopped-as-stalled
  (let [dir (fs/create-temp-dir)
        log (str (fs/path dir "l.log"))
        bin (script dir "cat >/dev/null; echo working; sleep 60")
        t0  (System/currentTimeMillis)
        r   (agent/launch! {:agent :codex :tools :read-only :cwd (str dir) :first-message "p"
                            :bin bin :budget "60s" :idle "1s" :out-file log})]
    (is (= :unavailable (:status r)))
    (is (= :stalled (-> r :unavailable :signal)))
    (is (str/includes? (-> r :unavailable :message) "wrote nothing for 1s"))
    (is (not (:timed-out? r)) "the budget did not stop it")
    (is (< (- (System/currentTimeMillis) t0) 30000) "stopped by its silence, long before its budget")))

(deftest a-call-that-keeps-writing-is-not-stalled
  (let [dir (fs/create-temp-dir)
        log (str (fs/path dir "l.log"))
        bin (script dir "cat >/dev/null; for i in 1 2 3 4 5 6 7 8; do echo tick $i; sleep 0.25; done")
        r   (agent/launch! {:agent :codex :tools :read-only :cwd (str dir) :first-message "p"
                            :bin bin :budget "60s" :idle "1s" :out-file log})]
    (is (not= :stalled (-> r :unavailable :signal)) "2s of output, never 1s without")
    (is (str/includes? (slurp log) "tick 8") "ran to its end")))

(deftest a-codex-silent-after-its-concluding-message-runs-to-its-budget
  ;; codex writes a long answer after its last message without streaming it: that silence is
  ;; composing, not a hung stream, so the idle watch leaves it to the budget.
  (let [dir (fs/create-temp-dir)
        log (str (fs/path dir "l.log"))
        bin (script dir (str "cat >/dev/null; printf 'exec\\nrg x in /w\\n succeeded in 1ms:\\n\\n"
                             "codex\\nThe premises hold.\\n'; sleep 3; printf 'tokens used\\n9\\n'"))
        r   (agent/launch! {:agent :codex :tools :read-only :cwd (str dir) :first-message "p"
                            :bin bin :budget "60s" :idle "1s" :out-file log})]
    (is (not= :stalled (-> r :unavailable :signal)) "3s of silence past a 1s idle, not stopped")
    (is (not (:timed-out? r)))
    (is (str/includes? (slurp log) "tokens used") "ran to its end")))

(deftest a-codex-silent-in-a-command-is-still-stalled
  (let [dir (fs/create-temp-dir)
        log (str (fs/path dir "l.log"))
        bin (script dir (str "cat >/dev/null; printf 'codex\\nReading the writer.\\n"
                             "exec\\nrg x in /w\\n'; sleep 60"))
        r   (agent/launch! {:agent :codex :tools :read-only :cwd (str dir) :first-message "p"
                            :bin bin :budget "60s" :idle "1s" :out-file log})]
    (is (= :stalled (-> r :unavailable :signal)) "its last message is behind it: the command hung")))

;; ── a log read again ────────────────────────────────────────────────────────

(deftest a-log-is-read-again-by-the-agent-that-wrote-it
  (let [f (str (fs/create-temp-file))]
    (spit f "{\"type\":\"system\",\"subtype\":\"init\",\"session_id\":\"s9\"}\n")
    (is (= "s9" (:session-id (agent/read-log :claude f))))
    (is (= "s9" (:session-id (agent/read-log nil f))) "nil: the default a call naming none runs on")
    (is (= :failed (:status (agent/read-log :codex f))) "codex reads it as its own, and finds no answer")))

;; ── the run directory, and the review claim ────────────────────────────────

(deftest an-agent-leaves-its-log-and-no-lock-in-its-run-directory
  (with-home [tmp "r-nolock"]
    (is (= 0 (:exit-code (agent/launch! (call tmp "r-nolock")))))
    (is (= ["agent.log"] (mapv (comp str fs/file-name) (fs/list-dir (cstate/run-dir "r-nolock"))))
        "no locks/ and no run.edn: the core is what says a loop runs")))

(deftest an-agent-is-ended-with-the-claim-it-runs-under
  (with-home [tmp "r-claim"]
    (let [real client/command!]
      (client/command! (client/ws-key :nido "ws-7") "create/ws-7"
                       {:command :create-workstream :identity {:project :nido :created-at "t"}})
      (binding [activity/*lease-ms* 400 activity/*renew-ms* 100]
        (with-redefs [client/command! (fn [k key c]
                                        (if (= :renew-review-claim (:command c))
                                          {:refused {:reason :claim-not-held}}
                                          (real k key c)))]
          (activity/with-claim :nido "ws-7" {:kind :diff-review :run-id "review-abc"}
            (fn []
              (let [t0 (System/currentTimeMillis)
                    r  (agent/launch! (call tmp "r-claim" :env {"FAKE_CLAUDE_DELAY_MS" "30000"}))]
                (is (= :lapsed (:status r)) "an agent killed by the lapse answers the lapse")
                (is (:lapsed? r))
                (is (not (:timed-out? r)) "and not its budget, which it never reached")
                (is (< (- (System/currentTimeMillis) t0) 10000)))
              (let [r (agent/launch! (call tmp "r-claim" :out-file (str tmp "/never.log")))]
                (is (= :lapsed (:status r)) "a call under a lapsed claim reads as lapsed")
                (is (not (:timed-out? r)))
                (is (not (fs/exists? (str tmp "/never.log"))) "and nothing is launched")))))))))

(deftest an-agent-launched-into-a-run-directory-nothing-made-yet-makes-it
  ;; A diff loop whose targets were all cached reaches its design verdict with no pass having
  ;; written into the run directory, and its stderr redirect needs the directory to exist.
  (with-home [tmp "r-made"]
    (let [err (str (fs/path (cstate/run-dir "r-fresh") "agent.err.log"))]
      (is (= 0 (:exit-code (agent/launch! (call tmp "r-fresh" :err-file err)))))
      (is (fs/exists? err)))))

(deftest launch!-acts-for-its-clutch-and-records-its-pid-while-it-runs
  ;; a headless agent runs in a checkout outside the home, so its clutch reaches it only through
  ;; its environment; and its pid is what adopt and split read to see it still running
  (with-home [tmp "r1"]
    (let [log (str (cstate/run-agent-log "r1"))
          bin (script tmp (str "until ls " log ".*.pid >/dev/null 2>&1; do sleep 0.05; done\n"
                               "echo \"$NIDO_HOME $NIDO_MACHINE\" > " tmp "/env.txt\n"
                               "cat " log ".*.pid > " tmp "/pid.txt"))]
      (with-redefs [clutch/current (constantly [:clutch {:name "x" :home "/m-x" :machine "/m"}])]
        (agent/launch! (call tmp "r1" :bin bin)))
      (is (= "/m-x /m" (str/trim (slurp (str (fs/path tmp "env.txt"))))))
      (is (some? (parse-long (str/trim (slurp (str (fs/path tmp "pid.txt"))))))
          "its pid is recorded while it runs")
      (is (empty? (fs/glob (fs/parent log) "*.pid")) "and the record goes once it exits"))))

;; ── a loop's launch, kept ───────────────────────────────────────────────────

(def ^:private a-loop-launch
  {:project :nido :loop "review-1" :stage :review :round 2 :role :review-judge :attempt :first})

(deftest a-launch-a-loop-makes-keeps-one-record-of-it-on-the-loop-s-stream
  (with-home [tmp "r1"]
    (let [k      (records/open-loop! :nido "review-1" {:ws "nido/ws-1" :kind :diff-review :target nil})
          before (System/currentTimeMillis)
          r      (agent/launch! (call tmp "r1" :env {"FAKE_CLAUDE_SESSION_ID" "session-xyz"}
                                      :loop-launch a-loop-launch))
          [l :as ls] (records/loop-records k {:kinds [:agent-launch]})]
      (is (= :answered (:status r)))
      (is (= 1 (count ls)) "one record, kept before launch! answered")
      (is (= {:kind :agent-launch :loop "review-1" :conversation "session-xyz" :provider :claude
              :stage :review :round 2 :role :review-judge :attempt :first :outcome :answered}
             (select-keys l [:kind :loop :conversation :provider :stage :round :role :attempt :outcome]))
          "the conversation is the report's, the outcome its :status")
      (is (string? (:launch l)))
      (is (<= before (:started-at l) (:ended-at l) (System/currentTimeMillis))))))

(deftest a-launch-no-loop-makes-keeps-none
  (with-home [tmp "r1"]
    (let [kept (atom [])]
      (with-redefs [records/append-loop! (fn [& args] (swap! kept conj args) true)]
        (agent/launch! (call tmp "r1"))
        (is (empty? @kept))
        (agent/launch! (call tmp "r1" :loop-launch a-loop-launch))
        (is (= 1 (count @kept)) "and one handed a loop launch keeps one")
        (agent/launch! (call tmp "r1" :loop-launch (dissoc a-loop-launch :stage)))
        (is (= 1 (count @kept)) "but not one naming no stage")))))

(deftest a-record-that-cannot-be-kept-never-fails-the-launch
  (with-home [tmp "r1"]
    (with-redefs [records/append-loop! (fn [& _] (throw (ex-info "core away" {})))]
      (let [err (java.io.StringWriter.)
            r   (binding [*err* err]
                  (agent/launch! (call tmp "r1" :loop-launch a-loop-launch)))]
        (is (= :answered (:status r)))
        (is (str/includes? (str err) "was not kept"))))))
