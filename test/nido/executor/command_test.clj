(ns nido.executor.command-test
  "The command executor runs a Job's declared argv and no agent: exit 0 is :completed, any other end
   :failed, and its output is the last NIDO-REPORT line its command printed — kept by the core
   whichever way the Attempt ended."
  (:require [babashka.fs :as fs]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [nido.core.domain :as d]
            [nido.core.turn :as turn]
            [nido.executor.command :as command]
            [nido.executor.registry :as registry]
            [nido.platform.core :as core]
            [nido.platform.enclosure :as enclosure]))

(deftest the-report-is-the-last-marked-line-that-reads-as-a-map
  (is (= {:subject "b"} (command/read-report "x\nNIDO-REPORT {:subject \"a\"}\nmid\nNIDO-REPORT {:subject \"b\"}\ntail\n")))
  (is (= {:subject "a"} (command/read-report "NIDO-REPORT {:subject \"a\"}\nNIDO-REPORT not a map\nNIDO-REPORT [1 2]")))
  (is (nil? (command/read-report "no report here\n")))
  (is (nil? (command/read-report ""))))

(deftest the-outcome-is-the-exit
  (let [{:keys [outcome launch]} (command/executor {})]
    (is (= {:outcome :completed :output {:subject "a"}} (outcome {:stdout "NIDO-REPORT {:subject \"a\"}" :exit 0})))
    (is (= {:outcome :failed :detail {:reason :exit :exit 2} :output {:subject "a"}}
           (outcome {:stdout "NIDO-REPORT {:subject \"a\"}" :exit 2})))
    (is (= :failed (:outcome (outcome {:stdout "" :exit nil}))) "ended other than by exiting: failed")
    (is (= ["bb" "nido:test"] (:argv (launch {:spec {:executor :command :argv ["bb" "nido:test"] :cwd "/x"}})))
        "it starts exactly the argv its spec names")))

(deftest the-registry-installs-it-under-command
  (is (contains? (registry/executors {}) :command))
  (is (not (contains? (registry/agents) :command)) "no agent a call may name"))

;; ── through the core's Attempt executor, as a run's Job ──────────────────────

(use-fixtures :each
  (fn [t]
    (let [root (str (fs/create-temp-dir {:prefix "command-exec"}))]
      (with-redefs [core/nido-root (constantly root)]
        (try (t) (finally (fs/delete-tree root)))))))

(defn- step! [s c]
  (let [[s2 _ r] (d/step s c)]
    (assert (nil? r) (pr-str r c))
    s2))

(defn- admitted-run
  "A command run `id` whose first Job runs `argv` in `cwd`, opened and admitted now."
  [id argv cwd & [extra]]
  (let [now (System/currentTimeMillis)
        s (step! d/empty-state {:command :start-unit-of-work :now now
                                :unit-of-work {:id id :project "p" :goal "g"}
                                :spec (merge {:executor :command :argv argv :cwd cwd} extra)})
        s (step! s (merge {:command :start-job :now now} (first (d/first-jobs-owed s))))]
    (step! s {:command :admit-job :job (key (first (:jobs s))) :now now})))

(defn- writer [state]
  (fn [{:keys [command]}]
    (let [p (promise)]
      (locking state
        (let [[s2 evs r] (d/step @state (assoc command :now (System/currentTimeMillis)))]
          (if r
            (deliver p {:refused r})
            (do (reset! state s2) (deliver p {:events evs :position 1})))))
      p)))

(defn- await-until [pred ms]
  (let [until (+ (System/currentTimeMillis) ms)]
    (loop []
      (or (pred) (when (< (System/currentTimeMillis) until) (Thread/sleep 50) (recur))))))

(defn- run-command [script & [extra]]
  (let [root   (str (core/nido-root))
        state  (atom (admitted-run "u" ["sh" "-c" script] root extra))
        runner (turn/start {:root root :executors (registry/executors {}) :default-executor :claude
                            :submit (writer state) :check-ms 60000})]
    (try
      (turn/changed! runner [{:ws "u" :state @state}])
      (await-until #(d/job-ended-statuses (:status (first (vals (:jobs @state))))) 20000)
      @state
      (finally (turn/stop! runner)))))

(deftest a-command-run-keeps-its-report-whether-it-passed-or-failed
  (testing "exit 0"
    (let [s (run-command "echo 'NIDO-REPORT {:subject \"c1\"}'; echo $NIDO_CORE_JOB > job; exit 0")]
      (is (= :done (d/unit-of-work-status s)))
      (is (= {:subject "c1"} (:output (d/summary s))))
      (is (= ["u first"] (fs/read-all-lines (str (core/nido-root) "/job")))
          "its environment names its Job")))
  (testing "a failing exit"
    (let [s (run-command "echo 'NIDO-REPORT {:subject \"c2\"}'; echo noise; exit 3")]
      (is (= :failed (d/unit-of-work-status s)))
      (is (= {:subject "c2"} (:output (d/summary s))) "the failed run's report is kept"))))

(deftest a-command-its-clock-ended-keeps-its-report
  (let [ex (command/executor {})
        o  (#'turn/recorded-outcome ex "/tmp/none" {:stdout "NIDO-REPORT {:subject \"abc\"}\nrunning…\n"}
                                    {:ended :clock :clock :start-to-close})]
    (is (= :cancelled (:outcome o)) "a clock that ran out cancels it")
    (is (= {:ended :clock :clock :start-to-close} (:launched o)) "carrying the launcher's Outcome, so its Job is Aborted")
    (is (= {:subject "abc"} (:output o)) "and the report it printed before the clock ran out")))

(deftest a-command-run-past-its-deadline-keeps-its-report
  (let [s (run-command "echo 'NIDO-REPORT {:subject \"c3\"}'; exec sleep 60" {:deadline-ms 2000})
        t (first (vals (:jobs s)))]
    (is (= {:reason :deadline} (:detail t)) "the launcher's clock ended it")
    (is (= {:subject "c3"} (:output (d/summary s))) "its run still says what it was about")))

(deftest a-cut-short-command-s-enclosure-is-ended-until-confirmed
  ;; The launcher ends the members it can read; while no reading answers it can name none. The
  ;; executor ends the Enclosure itself, and asks again until the end is confirmed.
  (let [members enclosure/members
        end!    enclosure/end!
        asked   (atom 0)
        blind?  (atom true)
        child   (str (core/nido-root) "/child")]
    (with-redefs [enclosure/members (fn [call id] (if @blind? {:unavailable true :why "blind"} (members call id)))
                  enclosure/end!    (fn [call id]
                                      (if (= 1 (swap! asked inc))
                                        {:ended false :why "blind"}
                                        (do (reset! blind? false) (end! call id))))]
      ;; a child its parent leaves behind, of a program that shows its Enclosure's tag
      (run-command (str "bb -e '(Thread/sleep 60000)' & echo $! > " child "; wait") {:deadline-ms 2000})
      (let [pid    (parse-long (first (fs/read-all-lines child)))
            alive? #(boolean (some-> (java.lang.ProcessHandle/of pid) (.orElse nil) .isAlive))]
        (is (await-until #(and (<= 2 @asked) (not (alive?))) 30000)
            "the descendant the launcher could not name is ended by the executor")))))
