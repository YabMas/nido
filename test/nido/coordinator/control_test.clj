;; test/nido/coordinator/control_test.clj
(ns nido.coordinator.control-test
  (:require [babashka.fs :as fs]
            [clojure.test :refer [deftest is testing]]
            [nido.coordinator.control :as control]
            [nido.coordinator.daemon.breakers :as breakers]
            [nido.coordinator.daemon.held-fires :as held]
            [nido.coordinator.record.state :as cstate]
            [nido.platform.core :as core]))

(deftest daemon-health-state-priority
  ;; halted beats everything; breaker beats running; running+alive = up; else down.
  (is (= :halted  (:state (control/daemon-health {:halted? true :alive? true
                                                 :breaker-count 1 :status {:status :running}}))))
  (is (= :breaker (:state (control/daemon-health {:halted? false :alive? true
                                                 :breaker-count 2 :status {:status :running}}))))
  (is (= :up      (:state (control/daemon-health {:halted? false :alive? true
                                                 :breaker-count 0 :status {:status :running}}))))
  ;; nil breaker-count is treated as zero (the `(or breaker-count 0)` guard), not an error.
  (is (= :up      (:state (control/daemon-health {:halted? false :alive? true
                                                 :breaker-count nil :status {:status :running}}))))
  (is (= :down    (:state (control/daemon-health {:halted? false :alive? false
                                                 :breaker-count 0 :status nil}))))
  (is (= :down    (:state (control/daemon-health {:halted? false :alive? true
                                                 :breaker-count 0 :status {:status :stopped}})))))

(deftest daemon-health-passes-through-heartbeat
  (is (= "2026-06-22T00:00:00Z"
         (:heartbeat-at (control/daemon-health {:halted? false :alive? true :breaker-count 0
                                               :status {:status :running
                                                        :heartbeat-at "2026-06-22T00:00:00Z"}})))))

(deftest queue-blocker-answers-will-this-envelope-run
  ;; nil = it runs. A breaker on ANOTHER trigger is invisible here by design:
  ;; the caller passes only its own trigger's state, so the dot's global
  ;; breaker-count can never leak in and read as "down".
  (is (nil? (control/queue-blocker {:alive? true :halted? false
                                   :status {:status :running} :trigger-tripped? false})))
  ;; This is the regression the rail dot caused: healthy daemon, unrelated
  ;; trigger tripped -> pickup must still promise the work runs.
  (is (nil? (control/queue-blocker {:alive? true :halted? false
                                   :status {:status :running} :trigger-tripped? false
                                   :breaker-count 3})))
  (is (= :breaker (control/queue-blocker {:alive? true :halted? false
                                         :status {:status :running} :trigger-tripped? true})))
  (is (= :halted (control/queue-blocker {:alive? true :halted? true
                                        :status {:status :halted} :trigger-tripped? false})))
  (is (= :daemon-down (control/queue-blocker {:alive? false :halted? false
                                             :status nil :trigger-tripped? false})))
  ;; Alive but not draining (booting/wedged) is down, not "running".
  (is (= :daemon-down (control/queue-blocker {:alive? true :halted? false
                                             :status {:status :stopped} :trigger-tripped? false}))))

(deftest queue-blocker-reports-the-actionable-reason-first
  ;; A dead process with a stale halted.edn is :daemon-down — resuming a daemon
  ;; that isn't running would not help, so aliveness outranks the halt file.
  (is (= :daemon-down (control/queue-blocker {:alive? false :halted? true
                                             :status {:status :halted} :trigger-tripped? true})))
  ;; A LIVE halted daemon writes :status :halted, which also fails the :running
  ;; check — halt must be reported before that, or the copy says "down" for a
  ;; daemon that is up and merely paused.
  (is (= :halted (control/queue-blocker {:alive? true :halted? true
                                        :status {:status :halted} :trigger-tripped? true}))))

(deftest clearing-a-breaker-leaves-a-persons-pause
  ;; 2026-10-27: clearing from the ops panel lifted four pauses and left their notes behind, so
  ;; breakers.edn read as paused while the triggers fired.
  (let [tmp (fs/create-temp-dir)]
    (try
      (with-redefs [core/nido-root (constantly (str tmp))]
        (breakers/disable-by-user! :brian :triage-new "stopped for now")
        (dotimes [_ 3] (breakers/record-failure! :brian :triage-new 3))
        (control/clear-breaker! :brian :triage-new)
        (let [e (get-in (breakers/read-all) [:brian :triage-new])]
          (is (false? (:tripped? e)) "the trip is cleared")
          (is (zero? (:consecutive-failures e)))
          (is (true? (:disabled-by-user? e)) "the pause stays")
          (is (= "stopped for now" (:note e)) "and so does its note")
          (is (breakers/tripped? :brian :triage-new) "so the daemon still skips it"))
        (control/resume-trigger! :brian :triage-new)
        (is (not (breakers/tripped? :brian :triage-new)) "only resuming lifts it"))
      (finally (fs/delete-tree tmp)))))

(deftest coordinator-pid-answers-only-a-live-intake-host
  (let [tmp (fs/create-temp-dir)]
    (try
      (with-redefs [core/nido-root (constantly (str tmp))]
        (cstate/ensure-dirs!)
        (spit (cstate/status-path) (pr-str {:pid (.pid (java.lang.ProcessHandle/current)) :status :running}))
        (is (= (.pid (java.lang.ProcessHandle/current)) (control/coordinator-pid)))
        (spit (cstate/status-path) (pr-str {:pid 999999999 :status :running}))
        (is (nil? (control/coordinator-pid)) "a heartbeat left by a dead host is no coordinator"))
      (finally (fs/delete-tree tmp)))))

;; ── held fires ([held-fire-decided]) ─────────────────────────────────────────

(defn- with-held-home [f]
  (let [tmp (fs/create-temp-dir)]
    (try
      (with-redefs [core/nido-root (constantly (str tmp))]
        (cstate/ensure-dirs!)
        (fs/create-dirs (fs/parent (cstate/triggers-path :brian)))
        (spit (cstate/triggers-path :brian)
              (pr-str {:triggers [{:name :watch :skill :fix :payload "{{event/id}}"
                                   :source {:type :manual} :limits {:budget "1h"}}]}))
        (f))
      (finally (fs/delete-tree tmp)))))

(defn- hold! [trigger identity]
  (held/hold! {:project :brian :trigger trigger :identity identity :ref "BR-1" :payload {:id "BR-1"}}))

(deftest a-held-fire-is-fired-only-while-its-breaker-is-closed-and-its-trigger-configured
  (with-held-home
    (fn []
      (hold! :watch "E1")
      (breakers/disable-by-user! :brian :watch "paused")
      (is (= [true] (map :breaker-open? (control/held-fires))) "listed with its breaker open")
      (is (re-find #"breaker .* is open" (:refused (control/fire-held! :brian :watch "E1"))))
      (is (= :held (:state (held/record :brian :watch "E1"))) "a refusal writes nothing")
      (testing "discard is not held back by the breaker"
        (hold! :watch "E2")
        (is (= :discarded (:state (control/discard-held! :brian :watch "E2")))))
      (breakers/enable! :brian :watch)
      (is (= [false] (map :breaker-open? (control/held-fires))))
      (is (= :firing (:state (control/fire-held! :brian :watch "E1"))))
      (is (= [:firing] (map :state (control/held-fires))) ":firing is listed until released")
      (is (re-find #"firing" (:refused (control/fire-held! :brian :watch "E1"))) "not :held any more")
      (is (:refused (control/discard-held! :brian :watch "E1")))
      (testing "a trigger no longer configured is refused"
        (hold! :gone "E3")
        (is (re-find #"no trigger gone" (:refused (control/fire-held! :brian :gone "E3"))))
        (is (= :held (:state (held/record :brian :gone "E3"))))))))
