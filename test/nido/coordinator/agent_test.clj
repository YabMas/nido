(ns nido.coordinator.agent-test
  "The job-client: launch! opens a Job for one agent call under its Owner, has the core admit it,
   runs its Attempt through platform-launch whatever the named agent's adapter says, under its
   budget, and answers a JobAnswer. The command lines themselves are the adapters' (see
   nido.executor.claude-test, nido.executor.codex-test)."
  (:require
   [babashka.fs :as fs]
   [babashka.process :as p]
   [cheshire.core :as json]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing use-fixtures]]
   [nido.platform.enclosure :as enclosure]
   [nido.platform.clutch :as clutch]
   [nido.platform.core :as core]
   [nido.coordinator.agent :as agent]
   [nido.coordinator.record.activity :as activity]
   [nido.coordinator.record.records :as records]
   [nido.coordinator.record.state :as cstate]
   [nido.core.client :as client]
   [nido.core.domain :as domain]
   [nido.executor.registry :as registry]
   [nido.platform.claude-accounts :as accounts]
   [nido.platform.launch :as platform-launch]
   [nido.review.launch :as launch]))

(use-fixtures :each
  ;; The waits these tests check are bounded, not how long the bounds are: an opener reads its Job
  ;; back often.
  (fn [t] (binding [agent/*poll-ms* 100] (t))))

(def fake-claude
  (str (fs/canonicalize "resources/test/fake-claude/claude")))

(def ^:private stream "nido/ws-agent")

(def ^:private owner {:kind :workstream :id stream})

(defmacro with-home
  "Run `body` with the nido root — and so the in-process core — at a fresh temp dir bound to `tmp`,
   the run `run-id`'s dir made."
  [[tmp run-id] & body]
  `(let [~tmp (fs/create-temp-dir)]
     (try
       (with-redefs [core/nido-root (constantly (str ~tmp))]
         (fs/create-dirs (cstate/run-dir ~run-id))
         ;; the workstream the calls are owned by, committed: no Job is opened under one that is not
         (client/command! stream (str "create/" stream)
                          {:command :create-workstream
                           :identity {:project :nido :created-at "2026-12-10T00:00:00Z"}})
         ~@body)
       (finally (fs/delete-tree ~tmp)))))

(defn- call [tmp run-id & {:as more}]
  (merge {:run-id run-id :cwd (str tmp) :first-message "/x" :bin fake-claude :budget "5m"
          :owner owner}
         more))

(defn- output [answer] (:output answer))

(defn- report
  "What a review reads of `answer` for call `c` (`nido.review.launch/answer-report`)."
  [answer c]
  (launch/answer-report answer c))

(defn- script
  "An executable shell script in `dir` running `body`."
  [dir body]
  (let [f (str (fs/path dir (str "bin-" (random-uuid))))]
    (spit f (str "#!/bin/sh\n" body "\n"))
    (p/shell "chmod" "+x" f)
    f))

(defn- job
  "The one Job of the in-process core's stream `k` whose id starts with `prefix`."
  [k prefix]
  (first (filter #(str/starts-with? (:id %) prefix) (vals (:jobs (:state (client/state k)))))))

;; ── the registry's answers, passed on ───────────────────────────────────────

(deftest the-registry-s-policy-is-passed-on-unchanged
  (is (= (registry/agents) (agent/agents)))
  (is (= (registry/default-agent) (agent/default-agent)))
  (is (= (registry/stand-in :codex) (agent/stand-in :codex)))
  (is (nil? (agent/stand-in :claude)))
  (is (= (registry/executes? :codex) (agent/executes? :codex)))
  (is (false? (agent/executes? nil))))

;; ── a budget ────────────────────────────────────────────────────────────────

(deftest a-budget-is-read-or-refused-as-a-value
  (doseq [[label b refusal] [["absent"     nil          {:refused :budget-undeclared}]
                             ["blank"      ""           {:refused :budget-undeclared}]
                             ["wrong unit" "1w"         {:refused :budget-unreadable :budget "1w"}]
                             ["prose"      "30 minutes" {:refused :budget-unreadable :budget "30 minutes"}]
                             ["too large"  "999999999999999999999999s"
                              {:refused :budget-unreadable :budget "999999999999999999999999s"}]
                             ["overflowing" "9223372036854775807d"
                              {:refused :budget-unreadable :budget "9223372036854775807d"}]]]
    (is (= refusal (agent/parse-budget-ms b)) (str label " is refused, never nil and never thrown")))
  (is (= 28800000 (agent/parse-budget-ms "8h")))
  (is (= 1000 (agent/parse-budget-ms "1s"))))

(deftest launch!-refuses-an-undeclared-or-unreadable-budget-before-anything-is-opened
  (with-home [tmp "r1"]
    (let [marker (str (fs/path tmp "spawned"))]
      (is (= {:answer :budget-refused :refused :budget-undeclared}
             (agent/launch! (call tmp "r1" :budget nil :bin (script tmp (str "touch " marker))))))
      (is (= {:answer :budget-refused :refused :budget-unreadable}
             (agent/launch! (call tmp "r1" :budget "1w"))))
      (is (not (fs/exists? marker)) "nothing was spawned")
      (is (empty? (:jobs (:state (client/state stream)))) "and no Job was opened"))))

;; ── the Job ─────────────────────────────────────────────────────────────────

(deftest a-call-is-a-job-its-owner-owns-admitted-run-and-ended-once
  (with-home [tmp "r1"]
    (let [r (agent/launch! (call tmp "r1" :job-type :review-judge
                                 :env {"FAKE_CLAUDE_SESSION_ID" "session-xyz"}))
          t (job stream "review-judge-")]
      (is (= :succeeded (:answer r)))
      (is (= (:id t) (:job r)) "the answer names the Job")
      (is (= {:status :completed :owner owner :type :review-judge}
             (select-keys t [:status :owner :type])))
      (is (= :succeeded (get-in t [:machine :state])))
      (is (= 1 (count (get-in t [:machine :attempts]))) "one Attempt, recorded before it started")
      (is (= {:code 0} (get-in t [:machine :attempts 0 :exit])))
      (is (string? (get-in t [:machine :attempts 0 :enclosure])) "in an Enclosure of its own")
      (is (map? (get-in t [:machine :attempts 0 :bound :launcher])) "bound to this process")
      (is (= "session-xyz" (get-in t [:machine :output :session-id]))
          "the core keeps what says how it went")
      (is (nil? (get-in t [:machine :output :tool-calls])) "never the transcript"))))

(deftest a-call-no-owner-owns-is-refused
  (with-home [tmp "r1"]
    (is (= {:answer :core-refused :reason :no-owner}
           (agent/launch! (dissoc (call tmp "r1") :owner))))))

(deftest a-call-whose-owner-ends-is-cancelled-and-its-attempt-ended
  (with-home [tmp "r1"]
    (is (:events (client/command! stream "open/parent"
                                  {:command :open-job :job "review-1" :type :review :owner owner
                                   :budget-ms 600000 :spec {}})))
    (let [ended (future (Thread/sleep 1500)
                        (client/command! stream "outcome/parent"
                                         {:command :record-outcome :job "review-1" :attempt 1
                                          :outcome :failed}))
          t0    (System/currentTimeMillis)
          r     (agent/launch! (call tmp "r1" :owner {:kind :job :id "review-1"} :stream stream
                                     :job-type :review-judge :env {"FAKE_CLAUDE_HANG_MS" "90000"}))]
      @ended
      (is (= :ended (:answer r)))
      (is (= :cancelled (:state r)) "its owner's end cancelled it")
      (is (< (- (System/currentTimeMillis) t0) 45000) "and its Attempt was ended, not awaited out")
      (is (= {:reason :owner-ended} (:detail (job stream "review-judge-")))))))

(deftest a-call-the-gate-does-not-admit-at-its-start-keeps-its-job
  ;; [order-is-class-then-arrival] the core refused its Attempt's record, its Job's lease gone: the Job
  ;; gives its admission back and is admitted again at its own place, never ended and opened anew
  ;; behind every Job opened since.
  (with-home [tmp "r1"]
    (let [real-recorder @#'agent/recorder
          real-command  client/command!
          refusals      (atom 1)
          given-back    (atom 0)]
      (with-redefs [agent/recorder   (fn [k job]
                                       (update (real-recorder k job) :attempt
                                               (fn [f] (fn [a] (if (<= 0 (swap! refusals dec))
                                                                 {:recorded :refused :reason :not-admitted}
                                                                 (f a))))))
                    client/command!  (fn [k key command]
                                       (let [o (real-command k key command)]
                                         ;; the dispatcher, which this in-process core runs none of
                                         (when (= :unadmit-job (:command command))
                                           (swap! given-back inc)
                                           (is (seq (:events o)) (pr-str o))
                                           (is (= :starved (get-in (job stream "review-judge-") [:machine :state])))
                                           (real-command k (str key "/again") {:command :admit-job :job (:job command)}))
                                         o))]
        (let [r (binding [agent/*poll-ms* 50] (agent/launch! (call tmp "r1" :job-type :review-judge)))]
          (is (= :succeeded (:answer r)) (pr-str (dissoc r :output)))
          (is (= 1 @given-back))
          (is (= 1 (count (filter #(str/starts-with? (:id %) "review-judge-") (vals (:jobs (:state (client/state stream)))))))
              "one Job throughout")
          (is (= (:job r) (:id (job stream "review-judge-")))))))))

(deftest a-call-whose-job-ended-before-its-completion-answers-the-job-s-end
  ;; [one-shot-call-seam] the call answered, but its owner's end cancelled the Job before nido
  ;; recorded the completion: the core refuses it, and the answer is the Job's end, not :succeeded
  (with-home [tmp "r1"]
    (is (:events (client/command! stream "open/parent"
                                  {:command :open-job :job "review-1" :type :review :owner owner
                                   :budget-ms 600000 :spec {}})))
    (let [real @#'agent/end-job!]
      (with-redefs [agent/end-job! (fn [k job outcome launched output & [m]]
                                     (when (= :completed outcome)
                                       (client/command! stream "outcome/parent"
                                                        {:command :record-outcome :job "review-1"
                                                         :attempt 1 :outcome :failed}))
                                     (real k job outcome launched output m))]
        (let [out (str (fs/path tmp "out.json"))
              ev  (json/generate-string {:type "result" :subtype "success" :is_error false :result ""
                                         :structured_output {:findings []}})
              r   (agent/launch! (call tmp "r1" :owner {:kind :job :id "review-1"} :stream stream
                                       :job-type :review-judge :schema "{}" :out-path out
                                       :bin (script tmp (str "echo '" ev "'"))))
              t   (job stream "review-judge-")]
          (is (= :cancelled (:status t)) "the owner's end committed first")
          (is (= :ended (:answer r)))
          (is (= :cancelled (:state r)) "the Job's committed end, not :succeeded")
          (is (not (fs/exists? out)) "and no answer is left for a reader to take as its verdicts")
          (is (= (:id t) (:job r))))))))

(deftest a-failed-call-whose-job-ended-first-answers-the-job-s-end
  ;; [one-shot-call-seam] the call failed, but its owner's end cancelled the Job before nido
  ;; recorded the failure: the answer is the Job's committed end, not nido's reading of it
  (with-home [tmp "r1"]
    (is (:events (client/command! stream "open/parent"
                                  {:command :open-job :job "review-1" :type :review :owner owner
                                   :budget-ms 600000 :spec {}})))
    (let [real @#'agent/end-job!]
      (with-redefs [agent/end-job! (fn [k job outcome launched output & [m]]
                                     (when (= :failed outcome)
                                       (client/command! stream "outcome/parent"
                                                        {:command :record-outcome :job "review-1"
                                                         :attempt 1 :outcome :failed}))
                                     (real k job outcome launched output m))]
        (let [r (agent/launch! (call tmp "r1" :owner {:kind :job :id "review-1"} :stream stream
                                     :job-type :review-judge :env {"FAKE_CLAUDE_EXIT_CODE" "7"}))
              t (job stream "review-judge-")]
          (is (= :cancelled (:status t)) "the owner's end committed first")
          (is (= :ended (:answer r)))
          (is (= :cancelled (:state r)) "the Job's committed end, not :failed")
          (is (= {:ended :exited :exit 7} (:outcome r))))))))

(deftest a-call-under-an-owner-that-ended-is-refused
  (with-home [tmp "r1"]
    (client/command! stream "open/parent" {:command :open-job :job "review-1" :type :review
                                           :owner owner :budget-ms 600000 :spec {}})
    (client/command! stream "outcome/parent" {:command :record-outcome :job "review-1" :attempt 1
                                              :outcome :completed})
    (is (= {:answer :core-refused :reason :owner-ended}
           (agent/launch! (call tmp "r1" :owner {:kind :job :id "review-1"} :stream stream))))))

(deftest a-command-runs-as-the-job-it-opens
  (with-home [tmp "r1"]
    (let [out (java.io.StringWriter.)
          r   (binding [*out* out]
                (agent/launch! {:argv ["sh" "-c" "echo \"job=$NIDO_CORE_JOB ws=$NIDO_CORE_WS\""]
                                :job-type :review :owner owner :budget "1m" :cwd (str tmp)}))
          t   (job stream "review-")]
      (is (= :succeeded (:answer r)))
      (is (= (str "job=" (:id t) " ws=" stream "\n") (str out))
          "its output is its caller's, and what runs in it is told the Job it is"))
    (let [r (binding [*out* (java.io.StringWriter.)]
              (agent/launch! {:argv ["sh" "-c" "exit 3"] :owner owner :budget "1m" :cwd (str tmp)}))]
      (is (= {:ended :exited :exit 3} (:outcome r))))))

(deftest an-agent-started-outside-a-workstream-is-told-the-stream-it-runs-on
  ;; what the commit gate tells it from the person's own chat by, which is told none
  (with-home [tmp "r1"]
    (let [env-file (str (fs/path tmp "env"))]
      (is (= :succeeded (:answer (agent/launch! (call tmp "r1" :owner nil :or-operator? true
                                                      :env {"FAKE_CLAUDE_ENV_FILE" env-file})))))
      (is (contains? (set (str/split-lines (slurp env-file))) (str "NIDO_CORE_WS=" (client/operator-key)))))))

(deftest a-launch-is-told-its-own-stream-alone-whatever-its-caller-says
  ;; the commit gate reads a landing's grant off the stream named: a second one would be another's
  (with-home [tmp "r1"]
    (let [out (java.io.StringWriter.)]
      (binding [*out* out]
        (agent/launch! {:argv ["sh" "-c" "echo \"ws=$NIDO_CORE_WS work=${NIDO_CORE_WORK-none} unit=${NIDO_CORE_UNIT-none}\""]
                        :job-type :review :owner owner :budget "1m" :cwd (str tmp)
                        :env {"NIDO_CORE_WS" "nido/other" "NIDO_CORE_WORK" "work:nido/r" "NIDO_CORE_UNIT" "u"}}))
      (is (= (str "ws=" stream " work=none unit=none\n") (str out)))))
  (let [told #(#'agent/stream-env % "j" {"NIDO_CORE_WS" "nido/ws-1" "NIDO_CORE_UNIT" "u"})]
    (is (= {"NIDO_CORE_JOB" "j" "NIDO_CORE_WORK" "work:nido/r" "NIDO_CORE_WS" nil "NIDO_CORE_UNIT" nil} (told "work:nido/r"))
        "a background run's is told no workstream")
    (is (= {"NIDO_CORE_JOB" "j" "NIDO_CORE_WORK" nil "NIDO_CORE_WS" "nido/ws-1" "NIDO_CORE_UNIT" "u"} (told "nido/ws-1"))
        "one on the stream this process runs on is told its unit")
    (is (nil? (get (told "nido/ws-2") "NIDO_CORE_UNIT")) "and one on another is not")))

(deftest a-call-that-names-no-directory-starts-in-this-process-s-by-its-full-path
  ;; a container's working directory is an absolute path: "." starts none
  (with-home [tmp "r1"]
    (let [dir (atom nil) start nido.platform.launch/start-attempt!]
      (with-redefs [nido.platform.launch/start-attempt! (fn [a & more] (reset! dir (:dir a)) (apply start a more))]
        (binding [*out* (java.io.StringWriter.)]
          (agent/launch! {:argv ["true"] :job-type :review :owner owner :budget "1m"})))
      (is (= (str (fs/absolutize ".")) @dir)))))

;; ── a call, run ─────────────────────────────────────────────────────────────

(deftest launch!-returns-the-given-session-id
  (with-home [tmp "r1"]
    (let [r (agent/launch! (call tmp "r1" :session-id "preset-id"
                                 :env {"FAKE_CLAUDE_SESSION_ID" "ignored-emitted-id"}))]
      (is (= "preset-id" (:session-id (output r))) "a pre-generated handle is returned, not the emitted one"))))

(deftest launch!-captures-session-id-and-answers
  (with-home [tmp "r1"]
    (let [r (output (agent/launch! (call tmp "r1" :env {"FAKE_CLAUDE_SESSION_ID" "session-xyz"})))]
      (is (= :answered (:status r)))
      (is (= :claude (:agent r)) "a call naming no agent runs on the one a turn runs on by default")
      (is (= 0 (:exit-code r)))
      (is (= "session-xyz" (:session-id r)))
      (is (fs/exists? (cstate/run-agent-log "r1")) "agent.log captured the stream"))))

(deftest launch!-surfaces-result-event-fields
  (with-home [tmp "r1"]
    (let [worked (output (agent/launch! (call tmp "r1" :env {"FAKE_CLAUDE_NUM_TURNS" "4"})))]
      (is (= 4 (:num-turns worked)))
      (is (false? (:result-error? worked))))
    (let [no-op (output (agent/launch! (call tmp "r1" :env {"FAKE_CLAUDE_NUM_TURNS" "0"
                                                            "FAKE_CLAUDE_RESULT_TEXT" "Unknown command: /triage-bug"})))]
      (is (= 0 (:num-turns no-op)) "zero turns surfaced for a no-op exit")
      (is (= "Unknown command: /triage-bug" (:result-text no-op))))))

(deftest launch!-ends-a-non-zero-exit-failed
  (with-home [tmp "r1"]
    (let [c (call tmp "r1" :env {"FAKE_CLAUDE_EXIT_CODE" "7"} :out-file (str tmp "/l.log"))
          r (agent/launch! c)]
      (is (= {:answer :ended :state :failed :outcome {:ended :exited :exit 7}} (dissoc r :job)))
      (let [rep (report r c)]
        (is (= 7 (:exit-code rep)))
        (is (= :failed (:status rep)))
        (is (string? (:why rep)))))))

(deftest a-stream-a-leftover-command-holds-open-does-not-hold-the-call
  ;; The agent answers and exits, but a command it started still holds its stdout: the call
  ;; answers once the agent exits, not when that command ends.
  (with-home [tmp "r1"]
    (let [bin (script tmp (str "cat >/dev/null\n"
                               "echo '{\"type\":\"result\",\"subtype\":\"success\",\"num_turns\":2,\"result\":\"ok\"}'\n"
                               "sleep 60 &"))
          t0  (System/currentTimeMillis)
          r   (agent/launch! (call tmp "r1" :bin bin))]
      (is (= :succeeded (:answer r)))
      (is (< (- (System/currentTimeMillis) t0) 30000) "bounded after the agent exits"))))

(deftest a-call-is-read-from-its-own-output-not-the-log-before-it
  ;; Calls of one run share its agent.log; a call that ends with no result must not answer with
  ;; an earlier call's.
  (with-home [tmp "r1"]
    (let [first-call (agent/launch! (call tmp "r1" :env {"FAKE_CLAUDE_NUM_TURNS" "4"
                                                         "FAKE_CLAUDE_RESULT_TEXT" "earlier"}))
          bin        (script tmp "cat >/dev/null; echo died mid-turn; exit 1")
          later      (agent/launch! (call tmp "r1" :bin bin))]
      (is (= 4 (:num-turns (output first-call))))
      (is (= :ended (:answer later)) "no result arrived in this call")
      (is (str/includes? (slurp (cstate/run-agent-log "r1")) "earlier") "the log keeps both calls")
      (is (str/includes? (slurp (cstate/run-agent-log "r1")) "died mid-turn")))))

(deftest launch!-aborts-at-its-budget
  (with-home [tmp "r1"]
    (let [t0 (System/currentTimeMillis)
          c  (call tmp "r1" :budget "1s" :env {"FAKE_CLAUDE_HANG_MS" "90000"} :out-file (str tmp "/l.log"))
          r  (agent/launch! c)
          elapsed (- (System/currentTimeMillis) t0)]
      (is (= :aborted (:state r)))
      (is (= {:ended :clock :clock :start-to-close} (:outcome r)))
      (is (= :timed-out (:status (report r c))))
      (is (true? (:timed-out? (report r c))))
      (is (< elapsed 45000) (str "took " elapsed "ms, of a 90s hang")))))

(deftest launch!-does-not-time-out-inside-its-budget
  (with-home [tmp "r1"]
    (is (false? (:timed-out? (output (agent/launch! (call tmp "r1"))))))))

(deftest launch!-redirects-stderr-to-err-file-when-given
  (with-home [tmp "r-err"]
    (let [err-path (str (fs/path tmp "agent.err.log"))]
      (agent/launch! (call tmp "r-err" :bin (script tmp "echo oops >&2; echo '{\"type\":\"result\",\"subtype\":\"success\",\"is_error\":false,\"result\":\"x\"}'")
                           :err-file err-path))
      (is (= "oops\n" (slurp err-path)) "stderr is captured to the given file")
      (is (not (str/includes? (slurp (cstate/run-agent-log "r-err")) "oops")) "and not into the log"))))

(deftest launch!-puts-stderr-in-the-log-when-no-err-file-is-named
  (with-home [tmp "r-err"]
    (agent/launch! (call tmp "r-err" :bin (script tmp "echo oops >&2")))
    (is (str/includes? (slurp (cstate/run-agent-log "r-err")) "oops")
        "a vendor's refusal printed on stderr is where its adapter reads it")))

(deftest launch!-writes-its-transcript-to-out-file-when-given
  (with-home [tmp "r-out"]
    (let [out-path (str (fs/path tmp "fix-lower-round-1.log"))
          r        (output (agent/launch! (call tmp "r-out" :env {"FAKE_CLAUDE_SESSION_ID" "s-out"}
                                                :out-file out-path)))]
      (is (str/includes? (slurp out-path) "\"subtype\":\"init\""))
      (is (not (fs/exists? (cstate/run-agent-log "r-out")))
          "and nothing goes to the run's shared log")
      (is (= "s-out" (:session-id r)) "the report is read from the named file")
      (is (= out-path (:log-path r))))))

(deftest a-call-outside-any-run-names-its-log
  (with-home [tmp "r1"]
    (is (= {:answer :core-refused :reason :no-log}
           (agent/launch! {:cwd (str tmp) :first-message "/x" :bin fake-claude :budget "5m"
                           :owner owner}))
        "no run and no log: nowhere to read its report from, said as a value")
    (let [log (str (fs/path tmp "judge.log"))
          r   (agent/launch! {:cwd (str tmp) :first-message "/x" :bin fake-claude :budget "5m"
                              :out-file log :owner owner})]
      (is (= :answered (:status (output r))))
      (is (fs/exists? log)))))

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
    (let [c (call tmp "r1" :env {"FAKE_CLAUDE_EXIT_CODE" "1" "FAKE_CLAUDE_RATE_LIMIT_STATUS" "rejected"}
                  :out-file (str tmp "/l.log") :fresh-log? true)
          r (report (agent/launch! c) c)]
      (is (= :unavailable (:status r)))
      (is (= "five_hour" (-> r :usage-limit :type)))
      (is (= :usage-limit (-> r :unavailable :signal))))
    (is (nil? (:usage-limit (output (agent/launch! (call tmp "r1" :env {"FAKE_CLAUDE_RATE_LIMIT_STATUS" "allowed"}))))))))

(deftest an-answered-schema-call-keeps-its-answer-at-out-path
  (with-home [tmp "r1"]
    (let [out  (str (fs/path tmp "out.json"))
          ev   (json/generate-string {:type "result" :subtype "success" :is_error false :result ""
                                      :structured_output {:findings []}})
          r    (agent/launch! (call tmp "r1" :schema "{}" :out-path out
                                    :bin (script tmp (str "echo '" ev "'"))))]
      (is (= :answered (:status (output r))))
      (is (= {:findings []} (json/parse-string (slurp out) true))))
    (testing "a schema call that ended in prose answered nothing the schema asked for"
      (let [out (str (fs/path tmp "out2.json"))
            r   (agent/launch! (call tmp "r1" :schema "{}" :out-path out))]
        (is (= :failed (:state r)))
        (is (not (fs/exists? out)))))))

(deftest a-call-whose-output-cannot-be-kept-is-failed-not-thrown
  (with-home [tmp "r1"]
    (testing "a log that cannot be written"
      (let [log (str (fs/create-dirs (fs/path tmp "a-dir.log")))]
        (is (= :failed (:state (agent/launch! (call tmp "r1" :out-file log)))))))
    (testing "an answer that cannot be kept"
      (let [out (str (fs/path tmp "no-such-dir" "out.json"))
            ev  (json/generate-string {:type "result" :subtype "success" :is_error false :result ""
                                       :structured_output {:findings []}})]
        (is (= :failed (:state (agent/launch! (call tmp "r1" :schema "{}" :out-path out
                                                    :bin (script tmp (str "echo '" ev "'")))))))))))

(deftest a-failed-call-leaves-no-earlier-answer-behind
  (with-home [tmp "r1"]
    (let [out (str (fs/path tmp "out.json"))]
      (spit out "{\"findings\": [\"an earlier call's\"]}")
      (let [r (agent/launch! (call tmp "r1" :schema "{}" :out-path out
                                   :env {"FAKE_CLAUDE_EXIT_CODE" "7"}))]
        (is (= :failed (:state r)))
        (is (not (fs/exists? out)) "the earlier answer is cleared before the call starts")))))

(deftest a-call-whose-end-cannot-be-recorded-keeps-no-answer-of-an-aborted-job
  ;; The answer is written before the Job's end is recorded. A recording that throws leaves by the
  ;; catch, which reads the Job's committed state: one already aborted answered nothing.
  (with-home [tmp "r1"]
    (let [out     (str (fs/path tmp "out.json"))
          ev      (json/generate-string {:type "result" :subtype "success" :is_error false :result ""
                                         :structured_output {:findings []}})
          end-job @#'agent/end-job!
          written (atom [])]
      (with-redefs [agent/end-job!      (fn [& args]
                                          (swap! written conj (fs/exists? out))
                                          (if (<= (count @written) 2)
                                            (throw (ex-info "the core went away" {}))
                                            (apply end-job args)))
                    agent/committed-end (constantly :aborted)]
        (let [r (agent/launch! (call tmp "r1" :schema "{}" :out-path out
                                     :bin (script tmp (str "echo '" ev "'"))))]
          (is (true? (first @written)) "the answer was there when its end was recorded")
          (is (not= :succeeded (:answer r)))
          (is (not (fs/exists? out)) "and is not left for a caller to read"))))))

(deftest a-call-whose-answer-file-cannot-be-deleted-answers-a-value
  (with-home [tmp "r1"]
    (let [out (str (fs/path tmp "out.json"))]
      (fs/create-dirs (fs/path out "held"))
      (let [r (atom nil)]
        (is (str/includes? (with-out-str (reset! r (agent/launch! (call tmp "r1" :schema "{}" :out-path out))))
                           "could not delete the answer kept at"))
        (is (map? @r))
        (is (not= :succeeded (:answer @r)))))))

(deftest a-fresh-log-holds-only-this-call
  (with-home [tmp "r1"]
    (let [log (str (fs/path tmp "l.log"))]
      (spit log "an earlier call's line\n")
      (agent/launch! (call tmp "r1" :out-file log :fresh-log? true))
      (is (not (str/includes? (slurp log) "an earlier call's line"))))))

(deftest a-call-its-agent-cannot-make-starts-nothing
  (with-home [tmp "r1"]
    (let [marker (str (fs/path tmp "spawned"))
          r (agent/launch! (call tmp "r1" :agent :codex :tools :full
                                 :bin (script tmp (str "touch " marker))))]
      (is (= :not-started (:answer r)))
      (is (str/includes? (:because r) "read-only"))
      (is (not (fs/exists? marker)))
      (is (= :failed (:status (job stream "agent-call-"))) "and its Job is ended, never left waiting"))))

(deftest a-call-whose-agent-will-not-start-is-failed-not-thrown
  (with-home [tmp "r1"]
    (let [log (str tmp "/l.log")
          r   (agent/launch! (call tmp "r1" :bin (str tmp "/no-such-binary") :out-file log))]
      (is (= :failed (:state r)))
      (is (str/includes? (slurp log) "No such file") "the wrapper's exec fails and says so in the log"))))

(deftest a-launch-that-throws-is-said-not-thrown
  (with-home [tmp "r1"]
    (with-redefs [nido.platform.launch/start-attempt! (fn [& _] (throw (ex-info "disk full" {})))]
      (let [r (agent/launch! (call tmp "r1" :out-file (str tmp "/l.log")))]
        (is (= :not-started (:answer r)))
        (is (str/includes? (:because r) "disk full"))))))

(deftest a-call-that-was-ended-is-over-only-once-its-enclosure-is
  (doseq [[what throws?] [["its clock ran out" false] ["it threw as it was awaited" true]]]
    (testing what
      (with-home [tmp "r1"]
        (let [seen (atom []) awaited (atom 0)
              job! #(job stream "agent-call-")]
          (binding [agent/*gone-retry-ms* 1]
            (with-redefs [nido.platform.launch/start-attempt!
                          (fn [a _] {:started true :job (:id a) :attempt 1 :enclosure "e" :started-at (System/currentTimeMillis)})
                          nido.platform.launch/await-outcome!
                          (fn [& _] (if (and throws? (= 1 (swap! awaited inc))) (throw (ex-info "cut off" {})) {:ended :clock :clock :heartbeat}))
                          nido.platform.launch/end-ended!
                          (fn [& _] (swap! seen conj (select-keys (job!) [:status :stuck]))
                            (if (< 3 (count @seen)) {:over true} {:over false :enclosure "e" :why "no answer"}))]
              (let [r (agent/launch! (call tmp "r1" :out-file (str tmp "/l.log")))]
                (is (= 4 (count @seen)) "asked until it is confirmed")
                (is (= [:running :running :running :running] (map :status @seen)) "its Job is not over while it may run")
                (is (every? :stuck (rest @seen)) "and reads stuck")
                (is (not= :succeeded (:state r)))
                (is (not= :running (:status (job!))))))))))))

(deftest a-call-whose-start-was-not-answered-ends-once-it-is-gone
  (with-home [tmp "r1"]
    (let [tries (atom 0) seen (atom [])
          status #(:status (job stream "agent-call-"))]
      (binding [agent/*gone-retry-ms* 1]
        (with-redefs [nido.platform.launch/start-attempt!
                      (fn [& _] {:started false :refused :host-refused :because "no answer" :may-run "e"})
                      nido.platform.launch/end-unanswered!
                      (fn [_ _ enclosure] (is (= "e" enclosure)) (swap! seen conj (status))
                        (if (< 3 (swap! tries inc)) {:over true} {:over false :enclosure "e" :why "no answer"}))]
          (let [r (agent/launch! (call tmp "r1" :out-file (str tmp "/l.log")))]
            (is (= [:not-started :host-refused] ((juxt :answer :refused) r)))
            (is (= [:running :running :running :running] @seen) "its Job is not over while it may run")
            (is (= :failed (status)))))))))

(deftest a-call-that-throws-once-its-start-was-made-ends-once-it-is-gone
  (with-home [tmp "r1"]
    (let [seen (atom []) over? #(< 2 (count @seen))]
      (binding [agent/*gone-retry-ms* 1]
        (with-redefs [nido.platform.launch/start-attempt!  (fn [& _] (throw (ex-info "thrown past its start" {})))
                      nido.platform.launch/start-open?     (fn [& _] (not (over?)))
                      nido.platform.launch/end-unanswered!
                      (fn [& _] (swap! seen conj (:status (job stream "agent-call-")))
                        (if (over?) {:over true} {:over false :enclosure "e" :why "no answer"}))]
          (let [r (agent/launch! (call tmp "r1" :out-file (str tmp "/l.log")))]
            (is (= :not-started (:answer r)))
            (is (= [:running :running :running] @seen) "its Job is not over while it may run")
            (is (= :failed (:status (job stream "agent-call-"))))))))))

(defn- after-the-end
  "An `await-outcome!` answering `f`'s in place of its own, once the Attempt has ended all the same:
   its wrapper writes into the test's home until then, which the test deletes."
  [f]
  (let [await! nido.platform.launch/await-outcome!]
    (fn [& args] (apply await! args) (f))))

(deftest an-attempt-that-ran-before-a-throw-is-still-metered
  ;; [every-attempt-is-metered] a throw after the Attempt ran — its output's last flush, say — ends
  ;; the Job with the usage its launcher kept, not with none
  (with-home [tmp "r1"]
    (let [ends  (atom [])
          usage {:cpu-ms 7 :mem-peak-bytes 1024}
          real  @#'agent/end-job!]
      (with-redefs [nido.platform.launch/await-outcome! (after-the-end #(throw (ex-info "flush failed" {})))
                    nido.platform.launch/kept-record    (fn [& _] {:usage usage})
                    agent/end-job! (fn [k job outcome launched output & [m]]
                                     (swap! ends conj [outcome m])
                                     (real k job outcome launched output m))]
        (let [r (agent/launch! (call tmp "r1" :out-file (str tmp "/l.log")))]
          ;; [one-shot-call-seam] it started, so it ran: never answered as nothing having run
          (is (= :ended (:answer r)))
          (is (= :failed (:state r)))
          (is (= [[:failed {:tokens {} :usage usage}]] (take 1 @ends))))))
    (testing "and with nothing kept, it is still measured — empty, never unmetered"
      (let [ends (atom [])
            real @#'agent/end-job!]
        (with-redefs [nido.platform.launch/await-outcome! (after-the-end #(throw (ex-info "flush failed" {})))
                      nido.platform.launch/kept-record    (fn [& _] nil)
                      agent/end-job! (fn [k job outcome launched output & [m]]
                                       (swap! ends conj [outcome m])
                                       (real k job outcome launched output m))]
          (agent/launch! (call tmp "r1" :out-file (str tmp "/l2.log")))
          (is (= [[:failed {:tokens {}}]] (take 1 @ends))))))))

;; An agent that says its conversation, one message with its tokens, and a result.
(def ^:private metered-output
  (->> [{:type "system" :subtype "init" :session_id "conv-9"}
        {:type "assistant" :message {:id "m1" :model "m" :content [{:type "text" :text "ok"}]
                                     :usage {:input_tokens 11 :output_tokens 5}}}
        {:type "result" :subtype "success" :num_turns 1 :is_error false :result "ok"}]
       (map json/generate-string)))

(defn- row-of
  "The AccountingRow the in-process core keeps of Job `id`."
  [id]
  (first (filter #(= id (:job %)) (:rows (client/accounting 0 (+ 60000 (System/currentTimeMillis)) stream)))))

(deftest an-end-whose-recording-throws-is-recorded-with-its-meter
  ;; [a-one-shot-call-is-metered-however-it-ends] the Attempt ran and was read, then the core client
  ;; threw as its end was recorded: the end is asked again, with the meter it was asked with
  (with-home [tmp "r1"]
    (let [real @#'agent/end-job!
          bin  (script tmp (str/join "\n" (map #(str "echo '" % "'") metered-output)))
          run  (fn [end!]
                 (with-redefs [agent/end-job! end!]
                   (let [r (agent/launch! (call tmp "r1" :bin bin :job-type :review-judge
                                                :out-file (str tmp "/" (random-uuid) ".log")))]
                     [r (row-of (:job r)) (Thread/interrupted)])))
          tokens (fn [row] (:conversations row))
          [_ whole _] (run real)]
      (is (seq (get (tokens whole) "conv-9")) "what an end recorded at once meters")
      (doseq [times [1 2 4]]
        (testing (str "the client throws " times " time(s) before the core has it")
          (let [left (atom times)
                [r row interrupted?]
                (run (fn [& args]
                       (if (nat-int? (swap! left dec))
                         (throw (ex-info "the core is restarting" {}))
                         (apply real args))))]
            (is (not= :not-started (:answer r)) "it ran")
            (is (= (tokens whole) (tokens row)) "its Job ended, with the tokens of its Attempt")
            (is (not interrupted?)))))
      (testing "the core had it, and only its answer was lost: asked again, it is metered once"
        (let [asked (atom 0)
              [r row _] (run (fn [& args]
                               (let [o (apply real args)]
                                 (if (= 1 (swap! asked inc)) (throw (ex-info "the answer was lost" {})) o))))]
          (is (= :succeeded (:answer r)))
          (is (< 1 @asked))
          (is (= (tokens whole) (tokens row)) "never the tokens twice")))
      (testing "the client was interrupted: the end is recorded, and the interrupt kept for the caller"
        (let [asked (atom 0)
              [r row interrupted?]
              (run (fn [& args]
                     (if (= 1 (swap! asked inc))
                       (throw (InterruptedException. "sleep interrupted"))
                       (apply real args))))]
          (is (not= :not-started (:answer r)))
          (is (= (tokens whole) (tokens row)))
          (is interrupted?))))))

(deftest a-retired-jobs-attempt-is-metered-under-its-own-key-alone
  ;; [every-attempt-is-metered] its stream holds none of a retired Job, so nothing there tells a
  ;; second meter of an Attempt from a first: only the Attempt's one key does
  (with-home [tmp "r1"]
    (let [end!  (fn [k id measured]
                  (client/command! stream k (cond-> {:command :record-outcome :job id :attempt 1 :outcome :failed}
                                              measured (assoc :measured measured))))
          own   (fn [id] (str "outcome/" stream "/" id "/1"))
          meter {:conversation "conv-a" :tokens {"m" {:input 4}}}]
      (doseq [i (range 101) :let [id (str "review-" i)]]
        (client/command! stream (str "open/" id) {:command :open-job :job id :type :review :owner owner
                                                  :budget-ms 600000 :spec {}})
        (end! (own id) id (when (zero? i) meter)))
      (is (nil? (job stream "review-0")) "the oldest left its stream")
      (is (= {"conv-a" {"m" {:input 4}}} (:conversations (row-of "review-0"))))
      (is (= {:error :meter-under-another-key} (end! "another key" "review-0" meter)))
      (is (:events (end! (own "review-0") "review-0" meter)) "its own key answers what it committed")
      (is (= {"conv-a" {"m" {:input 4}}} (:conversations (row-of "review-0"))) "its tokens counted once"))))

(deftest a-throw-before-its-output-was-read-meters-what-the-launcher-kept
  ;; [every-attempt-is-metered] nothing read the call's log before the throw, but its output was
  ;; kept: the tokens and the conversation it names are the Attempt's
  (with-home [tmp "r1"]
    (let [ends (atom [])
          real @#'agent/end-job!
          out  (->> [{:type "system" :subtype "init" :session_id "conv-9"}
                     {:type "assistant" :message {:id "m1" :model "m" :content [{:type "text" :text "ok"}]
                                                  :usage {:input_tokens 11 :output_tokens 5}}}]
                    (map #(str (json/generate-string %) "\n"))
                    (apply str))]
      (with-redefs [nido.platform.launch/await-outcome! (after-the-end #(throw (ex-info "flush failed" {})))
                    nido.platform.launch/kept-record    (fn [& _] {:stdout out})
                    agent/end-job! (fn [k job outcome launched output & [m]]
                                     (swap! ends conj m)
                                     (real k job outcome launched output m))]
        (agent/launch! (call tmp "r1" :out-file (str tmp "/l3.log")))
        (is (= "conv-9" (:conversation (first @ends))))
        (is (seq (:tokens (first @ends))))))))

(deftest a-throw-after-the-attempt-ran-answers-how-it-ended
  ;; [one-shot-call-seam] the Attempt ran out its clock and a later step threw: the call answers
  ;; the Job's end with the Outcome its Attempt ended with, never that nothing ran
  (with-home [tmp "r1"]
    (let [ends (atom [])
          real @#'agent/end-job!
          clock {:ended :clock :clock :start-to-close}]
      (with-redefs [nido.platform.launch/await-outcome! (after-the-end (constantly clock))
                    nido.platform.launch/kept-record    (fn [& _] (throw (ex-info "unreadable" {})))
                    agent/end-job! (fn [k job outcome launched output & [m]]
                                     (swap! ends conj [outcome launched])
                                     (real k job outcome launched output m))]
        (let [r (agent/launch! (call tmp "r1" :out-file (str tmp "/l.log")))]
          (is (= :ended (:answer r)))
          (is (= :aborted (:state r)))
          (is (= clock (:outcome r)))
          (is (= [:failed clock] (first @ends)) "ended with the Attempt's Outcome as launched"))))))

(deftest an-on-start-that-throws-ends-the-attempt-it-started
  ;; [one-shot-call-seam] the Attempt started, then the caller's :on-start threw: the Attempt is
  ;; ended with its tree and the call answers how it ended, never that nothing ran
  (with-home [tmp "r1"]
    (let [t0 (System/currentTimeMillis)
          r  (agent/launch! (call tmp "r1" :out-file (str tmp "/l.log")
                                  :env {"FAKE_CLAUDE_HANG_MS" "90000"}
                                  :on-start (fn [_] (throw (ex-info "caller broke" {})))))]
      (is (= :ended (:answer r)))
      (is (= :failed (:state r)))
      (is (some? (:outcome r)))
      (is (< (- (System/currentTimeMillis) t0) 45000) "ended, not run out"))))

(deftest a-core-client-interrupted-while-opening-the-job-is-said-not-thrown
  ;; [one-shot-call-seam] the client waits out a core restart in a sleep an interrupt ends
  (with-home [tmp "r1"]
    (with-redefs [nido.core.client/command! (fn [& _] (throw (InterruptedException. "sleep interrupted")))]
      (let [r (agent/launch! (call tmp "r1" :out-file (str tmp "/l.log")))
            interrupted? (Thread/interrupted)]
        (is (= :unreachable (:answer r)))
        (is (str/includes? (:cause r) "sleep interrupted"))
        (is interrupted? "the interrupt is kept for the caller")))))

(deftest an-unknown-agent-is-refused
  (with-home [tmp "r1"]
    (is (= {:answer :core-refused :reason :unknown-agent}
           (agent/launch! (call tmp "r1" :agent :nobody)))
        "a value, never thrown")))

;; ── a degenerate stream ─────────────────────────────────────────────────────

(defn- followed
  "A follower over `s`, fed in one chunk, with `degenerate`: [what it answered, what it wrote]."
  [s degenerate]
  (let [out (StringBuilder.)
        {:keys [feed! flush!]} (#'agent/follower #(.append out ^String %) identity degenerate)
        why (feed! s)]
    (flush!)
    [why (str out)]))

(deftest the-follower-stops-where-the-watch-trips
  (let [watch (fn [l] (cond (> (count l) (* 4 1024 1024)) :line-cap
                            (re-find #"\s{65537}" l) :whitespace-run))
        [why out] (followed (str "codex\n{\"findings\": []}" (apply str (repeat 200000 \space)) "}") watch)]
    (is (= :whitespace-run why))
    (is (< (count out) 140000) "cut near where it tripped, not copied whole"))
  (is (= :whitespace-run (first (followed (apply str (repeat 70000 "\n")) #(when (re-find #"\s{65537}" %) :whitespace-run))))
      "blank lines run on into one whitespace run")
  (is (= [nil "a\nb\nc"] (followed "a\nb\nc" (constantly nil))) "an ordinary stream is copied whole")
  (is (= [nil "a\n"] (followed "a\n" nil)) "with no watch, nothing is asked")
  (let [asked (atom [])]
    (followed "abc\n" #(do (swap! asked conj %) nil))
    (is (= ["abc"] @asked) "a completed line is asked about once, not doubled")))

(deftest a-stopped-watch-hands-on-the-output-once-and-is-done
  ;; A feed can still be running when the watch is stopped — a listing of megabytes took 5.4 s to
  ;; feed under load, and a feed blocks on its sink. Stopping waits for it and hands on the rest
  ;; once; it neither interrupts the feed (which threw away the chunk it had taken) nor drains past
  ;; it, and nothing is fed after the stop has answered — so what the caller then flushes and reads
  ;; is the whole output, never a fragment the watcher is still writing. Fails on a stop that
  ;; interrupts and joins the watching thread: the feed below is interruptible.
  (let [out     (str (apply str (repeat 40 "x")) "\n" (apply str (repeat 40 "y")))
        fed     (StringBuilder.)
        feeding (atom 0)
        after   (atom 0)
        stopped (atom false)
        feed!   (fn [^String chunk]
                  (swap! feeding inc)
                  (try
                    (when @stopped (swap! after inc))
                    (Thread/sleep 1500)                 ; blocked, as a feed writing its sink is
                    (locking fed (.append fed chunk))
                    nil
                    (finally (swap! feeding dec))))]
    (with-redefs [nido.platform.launch/kept-record (fn [_ _] {:stdout out})
                  agent/job-of                     (fn [_ _] {:status :running})]
      (let [stop (#'agent/watch! "s" "j" (Thread/currentThread) feed! (atom nil) (atom false) (atom false))]
        (Thread/sleep 300)
        (stop)
        (reset! stopped true)
        (is (zero? @feeding) "no feed is still running once the stop has answered")
        (Thread/sleep 400)
        (is (zero? @after) "nothing is fed after the stop has answered")
        (is (= out (str fed)) "the output is handed on whole, once")))))

(defn- gone?
  "Whether process `pid` has ended, waited for as long as a loaded machine may take to end one."
  [pid]
  (loop [left 600]
    (let [ph (java.lang.ProcessHandle/of pid)]
      (cond (not (and (.isPresent ph) (.isAlive (.get ph)))) true
            (zero? left) false
            :else (do (Thread/sleep 100) (recur (dec left)))))))

(deftest a-running-codex-that-runs-to-whitespace-is-stopped
  ;; Through the real record: the watch, not the budget, ends a reply that never stops.
  (with-home [tmp "r1"]
    (let [log (str (fs/path tmp "l.log"))
          pid (str (fs/path tmp "codex.pid"))
          ;; bounded in what it writes and how long it lives, for a run that never ends it; it
          ;; outlives the budget and every wait below, so nothing here passes by its own end
          bin (script tmp (str "echo $$ > " pid "; cat >/dev/null; printf 'exec\\nrg x\\n'; "
                               "head -c 200000 /dev/zero | tr '\\0' ' '; exec sleep 120"))
          t0  (System/currentTimeMillis)
          c   {:agent :codex :tools :read-only :cwd (str tmp) :first-message "p"
               :bin bin :budget "60s" :out-file log :owner owner}
          r   (agent/launch! c)]
      (is (= {:ended :on-request} (:outcome r)))
      (is (= :degenerate-output (-> (report r c) :unavailable :signal)))
      (is (not (:timed-out? (report r c))))
      (is (< (- (System/currentTimeMillis) t0) 30000) "stopped by its stream, long before its budget")
      (is (gone? (parse-long (str/trim (slurp pid)))) "its process is ended, not only the wait for it")
      (is (re-find #"^exec \d{4}-\d\d-\d\dT\d\d:\d\d:\d\dZ\nrg x\n" (slurp log))
          "the adapter keeps each line: the exec header carries the time it was seen"))))

;; ── :idle — a stream gone silent ───────────────────────────────────────────

(deftest a-call-silent-past-its-idle-is-stopped-as-stalled
  (with-home [tmp "r1"]
    (let [log (str (fs/path tmp "l.log"))
          bin (script tmp "cat >/dev/null; echo working; sleep 60")
          t0  (System/currentTimeMillis)
          c   {:agent :codex :tools :read-only :cwd (str tmp) :first-message "p"
               :bin bin :budget "60s" :idle "1s" :out-file log :owner owner}
          r   (agent/launch! c)]
      (is (= {:ended :clock :clock :heartbeat} (:outcome r)))
      (is (= :timed-out (:status (report r c))) "Aborted on its heartbeat: :timed-out, never :unavailable")
      (is (nil? (:unavailable (report r c))))
      (is (str/includes? (:stalled (report r c)) "wrote nothing for 1s"))
      (is (< (- (System/currentTimeMillis) t0) 30000) "stopped by its silence, long before its budget"))))

(deftest a-judges-container-is-told-what-it-writes
  ;; The Job is caught where its Enclosure is wrapped: no container is made here.
  (with-home [tmp "r1"]
    (let [log  (str (fs/path tmp "l.log"))
          make enclosure/make
          seen (atom nil)
          run! (fn [call]
                 (reset! seen nil)
                 (with-redefs [enclosure/make (fn [owner class opts] (assoc (make owner class {:driver :container}) :caps (:caps opts {})))
                               enclosure/wrap (fn [enc argv _] (reset! seen [enc argv]) (throw (ex-info "caught" {})))]
                   (agent/launch! (merge {:cwd (str tmp) :first-message "p" :budget "20s" :out-file log :owner owner} call)))
                 @seen)]
      (let [[enc argv] (run! {:agent :codex :tools :read-only})
            {:keys [agent-home writes]} (get-in enc [:caps :reads-only])]
        (is (some #{"danger-full-access"} argv))
        (is (= "codex" agent-home))
        (is (= (str log ".answer") (first writes)))
        (is (re-find #"/launch/jobs/.+/attempt-1$" (second writes)) "and the Attempt's own record")
        (is (= 2 (count writes))))
      (let [[enc _] (run! {:agent :claude :tools :read-only})]
        (is (= "claude" (get-in enc [:caps :reads-only :agent-home])))
        (is (= 1 (count (get-in enc [:caps :reads-only :writes])))))
      (is (nil? (get-in (first (run! {:agent :claude})) [:caps :reads-only])) "a call that works is not held to reading"))))

(deftest an-account-that-refused-a-call-is-marked-spent-once-the-job-says-so
  ;; [effects-recorded-before-attempted] Its Enclosure is a container's only as the call sees it:
  ;; none is made here.
  (with-home [tmp "r1"]
    (let [bin    (script tmp (str "cat >/dev/null; echo '{\"type\":\"rate_limit_event\",\"rate_limit_info\":"
                                  "{\"status\":\"rejected\",\"resetsAt\":5,\"rateLimitType\":\"five_hour\"}}'; exit 1"))
          make   enclosure/make
          start! platform-launch/start-attempt!
          driver (atom nil)
          spent  (atom [])]
      (with-redefs [enclosure/make (fn [& args] (let [enc (apply make args)]
                                                  (reset! driver (:driver enc))
                                                  (assoc enc :driver :container)))
                    platform-launch/start-attempt! (fn [spec enc] (start! spec (assoc enc :driver @driver)))
                    accounts/for-call (fn [_] {:account "work" :token "t"})
                    accounts/spent!   (fn [& args]
                                        (swap! spent conj [args (:status (job stream "agent-call-"))]))]
        (agent/launch! {:agent :claude :cwd (str tmp) :first-message "p" :bin bin :budget "60s"
                        :out-file (str (fs/path tmp "l.log")) :owner owner}))
      (is (= [[["work" 5000 "usage limit five_hour"] :failed]] @spent)))))

(deftest a-call-that-keeps-writing-is-not-stalled
  (with-home [tmp "r1"]
    (let [log (str (fs/path tmp "l.log"))
          bin (script tmp "cat >/dev/null; for i in $(seq 1 16); do echo tick $i; sleep 0.25; done")
          r   (agent/launch! {:agent :codex :tools :read-only :cwd (str tmp) :first-message "p"
                              :bin bin :budget "60s" :idle "3s" :out-file log :owner owner})]
      (is (not= {:ended :clock :clock :heartbeat} (:outcome r)) "4s of output, never 3s without — start-up under load included")
      (is (str/includes? (slurp log) "tick 16") "ran to its end"))))

(deftest a-codex-silent-after-its-concluding-message-runs-to-its-budget
  ;; codex writes a long answer after its last message without streaming it: that silence is
  ;; composing, not a hung stream, so the heartbeat leaves it to the budget.
  (with-home [tmp "r1"]
    (let [log (str (fs/path tmp "l.log"))
          bin (script tmp (str "cat >/dev/null; printf 'exec\\nrg x in /w\\n succeeded in 1ms:\\n\\n"
                               "codex\\nThe premises hold.\\n'; sleep 6; printf 'tokens used\\n9\\n'"))
          r   (agent/launch! {:agent :codex :tools :read-only :cwd (str tmp) :first-message "p"
                              :bin bin :budget "60s" :idle "4s" :out-file log :owner owner})]
      (is (not= {:ended :clock :clock :heartbeat} (:outcome r)) "6s of silence past a 4s idle, not stopped")
      (is (str/includes? (slurp log) "tokens used") "ran to its end"))))

(deftest a-codex-silent-in-a-command-is-still-stalled
  (with-home [tmp "r1"]
    (let [log (str (fs/path tmp "l.log"))
          bin (script tmp (str "cat >/dev/null; printf 'codex\\nReading the writer.\\n"
                               "exec\\nrg x in /w\\n'; sleep 60"))
          r   (agent/launch! {:agent :codex :tools :read-only :cwd (str tmp) :first-message "p"
                              :bin bin :budget "60s" :idle "1s" :out-file log :owner owner})]
      (is (= {:ended :clock :clock :heartbeat} (:outcome r)) "its last message is behind it: the command hung"))))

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
    (is (= 0 (:exit-code (output (agent/launch! (call tmp "r-nolock"))))))
    (is (= ["agent.log"] (mapv (comp str fs/file-name) (fs/list-dir (cstate/run-dir "r-nolock"))))
        "no locks/ and no run.edn: the core is what says a loop runs")))

(deftest an-agent-is-ended-with-the-claim-it-runs-under
  (with-home [tmp "r-claim"]
    (let [real     client/command!
          pid-file (str tmp "/agent.pid")
          ;; the agent's own process: the fake takes the shell's place
          bin      (script tmp (str "echo $$ > " pid-file ".new; mv " pid-file ".new " pid-file "; exec " fake-claude " \"$@\""))]
      (client/command! (client/ws-key :nido "ws-7") "create/ws-7"
                       {:command :create-workstream :identity {:project :nido :created-at "t"}})
      ;; The core refuses the first renewal after the agent runs, however long its start took.
      (binding [activity/*renew-ms* 100]
        (with-redefs [client/command! (fn [k key c]
                                        (if (and (= :renew-review-claim (:command c)) (fs/exists? pid-file))
                                          {:refused {:reason :claim-not-held}}
                                          (real k key c)))]
          (activity/with-claim :nido "ws-7" {:kind :diff-review :run-id "review-abc"}
            (fn []
              ;; left alone the agent answers after four minutes, inside its five-minute budget
              (let [c (call tmp "r-claim" :bin bin :env {"FAKE_CLAUDE_HANG_MS" "240000"} :out-file (str tmp "/c.log"))
                    r (agent/launch! c)]
                (is (= {:ended :on-request} (:outcome r)) "an agent killed by the lapse")
                (is (= :lapsed (:status (report r c))) "answers the lapse")
                (is (not (:timed-out? (report r c))) "and not its budget, which it never reached")
                (is (gone? (parse-long (str/trim (slurp pid-file)))) "its process is ended")
                (is (not (str/includes? (slurp (str tmp "/c.log")) "\"type\":\"result\""))
                    "and was ended at its work, never having answered"))
              (let [r (agent/launch! (call tmp "r-claim" :out-file (str tmp "/never.log")))]
                (is (= {:answer :core-refused :reason :review-claim-lapsed} r)
                    "a call under a lapsed claim opens nothing")
                (is (not (fs/exists? (str tmp "/never.log"))) "and nothing is launched")))))))))

(deftest an-agent-launched-into-a-run-directory-nothing-made-yet-makes-it
  ;; A diff loop whose targets were all cached reaches its design verdict with no pass having
  ;; written into the run directory, and its stderr redirect needs the directory to exist.
  (with-home [tmp "r-made"]
    (let [err (str (fs/path (cstate/run-dir "r-fresh") "agent.err.log"))]
      (is (= 0 (:exit-code (output (agent/launch! (call tmp "r-fresh" :err-file err))))))
      (is (fs/exists? err)))))

(deftest launch!-acts-for-its-clutch
  ;; a headless agent runs in a checkout outside the home, so its clutch reaches it only through
  ;; its environment
  (with-home [tmp "r1"]
    (let [bin (script tmp (str "echo \"$NIDO_HOME $NIDO_MACHINE\" > " tmp "/env.txt"))]
      (with-redefs [clutch/current (constantly [:clutch {:name "x" :home "/m-x" :machine "/m"}])]
        (agent/launch! (call tmp "r1" :bin bin)))
      (is (= "/m-x /m" (str/trim (slurp (str (fs/path tmp "env.txt")))))))))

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
      (is (= :succeeded (:answer r)))
      (is (= :review-judge (:type (job stream "review-judge-"))) "the role it runs as is its JobType")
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
        (is (= :succeeded (:answer r)))
        (is (str/includes? (str err) "was not kept"))))))

;; ── a Session's downs ────────────────────────────────────────────────────────

(deftest a-sessions-down-is-committed-with-what-its-chat-was-metered-at
  (with-home [tmp "r-svc"]
    (let [k (client/session-key "nido" "inst-a")]
      (agent/record-session-member! {:session k :project "nido" :instance-id "inst-a" :name "a" :member {} :up? true})
      (is (= {:answer :committed :session k}
             (agent/commit-session-down! {:session k :measured {:conversations {"c" {"m" {:input 2}}} :unread "why"}})))
      (is (int? (get-in (client/state k) [:state :down-at])) "the Session stays held")
      (is (= [[{"c" {"m" {:input 2}}} "why"]]
             (map (juxt :conversations :unread)
                  (filter #(= k (:session %)) (:rows (client/accounting 0 Long/MAX_VALUE)))))
          "its one row says so once it is read back from the log"))))

(deftest a-down-of-a-session-never-recorded-is-refused
  (with-home [tmp "r-svc2"]
    (is (= {:answer :core-refused :reason :not-a-session}
           (agent/commit-session-down! {:session (client/session-key "nido" "nobody")})))))

;; ── a chat's Enclosure and conversations ─────────────────────────────────────

(deftest a-sessions-chat-enclosure-is-recorded-once-per-bring-up
  (with-home [tmp "r-chat"]
    (let [k     (client/session-key "nido" "inst-c")
          opts  {:session k :project "nido" :instance-id "inst-c"}
          opened (agent/open-chat-enclosure! opts)
          enc    (:enclosure opened)]
      (is (= :opened (:answer opened)))
      (is (= [{:kind :session :id k} :session] [(:owner enc) (:class enc)])
          "a :session Enclosure owned by the Session, which is recorded before it")
      (is (= enc (:enclosure (agent/open-chat-enclosure! opts)))
          "every chat start until the next down runs in that one")
      (is (= {:answer :committed :session k} (agent/commit-session-down! {:session k})))
      (let [next-up (:enclosure (agent/open-chat-enclosure! opts))]
        (is (some? next-up))
        (is (not= (:id enc) (:id next-up)) "after a down the next chat start opens one of its own"))
      (is (= 2 (count (get-in (client/state k) [:state :chat-enclosures])))
          "each recorded on the Session, so the reaper ends the one the down was committed after"))))

(deftest a-chats-conversation-is-recorded-on-its-session-or-its-operator
  (with-home [tmp "r-chat-conv"]
    (let [k (client/session-key "nido" "inst-d")]
      (agent/open-chat-enclosure! {:session k :project "nido" :instance-id "inst-d"})
      (is (= {:answer :recorded} (agent/record-chat-conversation! {:session k :conversation "conv-s"})))
      (is (= #{"conv-s"} (domain/session-chat-conversations (:state (client/state k)))))
      (agent/commit-session-down! {:session k})
      (is (= #{} (domain/session-chat-conversations (:state (client/state k))))
          "a down's row has carried it: the next is metered from what is recorded after it")
      (is (= {:answer :recorded} (agent/record-chat-conversation! {:conversation "conv-op"})))
      (is (contains? (get-in (client/state (client/operator-key)) [:state :chat-conversations]) "conv-op")
          "a chat run for no Session records its conversation on its clutch's operator"))))

;; ── a Job its stream retired ────────────────────────────────────────────────

(defn- reads
  "Redefine the core client so stream `k` answers each of `states` in turn (the last thereafter)
   and its AccountingRows are `rows`; then run `f`."
  [k states rows f]
  (let [left (atom states)]
    (with-redefs [client/state      (fn [k'] (is (= k k'))
                                      (let [[s & more] @left] (when more (reset! left more)) {:state s}))
                  client/accounting (fn [_ _ prefix] (is (= k prefix)) {:rows rows})]
      (f))))

(def ^:private retired-row
  {:ws "operator:clutch" :job "test-suite-1" :type :test-suite :outcome :cancelled :ended-at 5})

(deftest an-opener-reads-a-retired-job-from-its-row
  (testing "held before, now absent: the Job its stream retired reads as its row records it"
    (reads "operator:clutch"
           [{:jobs {"test-suite-1" {:id "test-suite-1" :status :running :machine {:state :pending :attempts []}}}}
            {:jobs {}}]
           [retired-row (assoc retired-row :job "other")]
           (fn []
             (is (= {:ended :cancelled} (#'agent/admitted "operator:clutch" "test-suite-1"))
                 "its opener sees it ended, as it would have read it held"))))
  (testing "never observed, already absent: opened and retired before its first read"
    (reads "operator:clutch" [{:jobs {}}] [(assoc retired-row :outcome :aborted)]
           (fn []
             (is (= {:ended :aborted} (#'agent/admitted "operator:clutch" "test-suite-1")))
             (is (= {:id "test-suite-1" :status :cancelled :machine {:state :aborted} :retired? true}
                    (#'agent/job-of "operator:clutch" "test-suite-1"))
                 "an Aborted Job reads :cancelled, its machine Aborted, as a held one does"))))
  (testing "a completed one reads completed"
    (reads "operator:clutch" [{:jobs {}}] [(assoc retired-row :outcome :succeeded)]
           (fn [] (is (= {:ended :completed} (#'agent/admitted "operator:clutch" "test-suite-1"))))))
  (testing "neither held nor recorded: waited on, then given up as unreachable"
    (with-redefs [agent/unreachable-for-ms 250]
      (reads "operator:clutch" [{:jobs {}}] []
             (fn [] (is (string? (:unreachable (#'agent/admitted "operator:clutch" "test-suite-1"))))))))
  (testing "the follower reads a retired cancelled Job as cancelled"
    (reads "operator:clutch" [{:jobs {}}] [retired-row]
           (fn [] (is (= :cancelled (:status (#'agent/job-of "operator:clutch" "test-suite-1"))))))))
