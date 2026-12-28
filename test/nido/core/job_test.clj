(ns nido.core.job-test
  "The one Job machine, fit, the Job clocks and the rows (the factory design, ws-20261205-0d3cbd)."
  (:require [clojure.test :refer [deftest is testing]]
            [nido.core.job :as job]))

(defn- opened [& {:as over}]
  (merge {:id "j" :type :judge :owner {:kind :job :id "parent"} :input {} :requests []
          :timeouts {:budget 1000} :opened-at 100 :admissions [] :state :pending :attempts []}
         over))

(defn- step [j & events]
  (reduce (fn [j e] (let [r (job/transition j e)]
                      (if (:refused r) (throw (ex-info "refused" {:r r :e e})) r)))
          j events))

(defn- attempt [n at] {:n n :enclosure "e" :bound {:session "s"} :started-at at})

(deftest a-launch-outcome-and-its-report-decide-the-state
  (let [running (step (opened) {:event :admitted :at 200} {:event :attempt-started :at 210 :attempt (attempt 1 210)})]
    (testing "exited 0, completed, with an output: succeeded, carrying it"
      (let [j (step running {:event :attempt-ended :at 300 :n 1 :outcome {:ended :exited :exit 0}
                             :report {:status :completed :output {:ok true}}})]
        (is (= :succeeded (:state j)))
        (is (= {:ok true} (:output j)))
        (is (= [{:from 200 :to 300}] (:admissions j)))
        (is (= {:code 0} (:exit (first (:attempts j)))))))
    (testing "asked: Held, its admission closed"
      (let [j (step running {:event :attempt-ended :at 300 :n 1 :outcome {:ended :exited :exit 0}
                             :report {:status :asked}})]
        (is (= :held (:state j)))
        (is (= [{:from 200 :to 300}] (:admissions j)))))
    (testing "a clock ran out: aborted; ended on request: cancelled; anything else: failed"
      (is (= :aborted (:state (step running {:event :attempt-ended :at 300 :n 1 :outcome {:ended :clock :clock :heartbeat}}))))
      (is (= :cancelled (:state (step running {:event :attempt-ended :at 300 :n 1 :outcome {:ended :on-request}}))))
      (is (= :failed (:state (step running {:event :attempt-ended :at 300 :n 1 :outcome {:ended :exited :exit 1}
                                            :report {:status :completed :output {}}}))))
      (is (= :failed (:state (step running {:event :attempt-ended :at 300 :n 1 :outcome {:ended :exited :exit 0}
                                            :report {:status :completed}})))
          "no output, no success"))))

(deftest a-terminal-job-never-leaves-its-state
  (let [j (step (opened) {:event :cancelled :at 150})]
    (is (= {:refused :terminal} (job/transition j {:event :admitted :at 160})))
    (is (= {:refused :terminal} (job/transition j {:event :resumed :at 160})))))

(deftest held-starved-and-aborted-are-distinct
  (let [j (opened)]
    (is (= :starved (:state (step j {:event :starved :at 110}))))
    (is (= :held (:state (step j {:event :held :at 110}))))
    (is (= :aborted (:state (step j {:event :expired :at 110 :clock :budget}))))
    (is (= {:refused :not-held} (job/transition j {:event :resumed :at 110})))
    (is (= {:refused :not-admitted}
           (job/transition j {:event :attempt-started :at 110 :attempt (attempt 1 110)})))))

(deftest every-request-must-fit-at-once
  (is (job/fits? [{:resource "memory" :amount 4} {:resource "test-slot" :amount 1}] {"memory" 8 "test-slot" 1}))
  (is (not (job/fits? [{:resource "memory" :amount 4} {:resource "test-slot" :amount 1}] {"memory" 8 "test-slot" 0})))
  (is (not (job/fits? [{:resource "wip:judge" :amount 1}] {})) "an absent resource does not fit")
  (is (job/fits? [] {})))

(deftest the-budget-counts-admitted-time-only
  (let [j (step (opened :timeouts {:budget 100 :schedule-to-start 50})
                {:event :admitted :at 200} {:event :held :at 260}
                {:event :resumed :at 900} {:event :admitted :at 1000})]
    (is (nil? (job/expired j 1030)) "60 + 30 admitted: under 100, the 740 held spent none")
    (is (= :budget (job/expired j 1040))))
  (is (= :schedule-to-start (job/expired (opened :timeouts {:budget 100 :schedule-to-start 50}) 150)))
  (is (nil? (job/expired (opened :timeouts {:budget 100 :schedule-to-start 50}) 149)))
  (is (nil? (job/expired (opened :timeouts {:until :session-down}) 10000000)) "a service Job has no clock"))

(deftest a-held-jobs-last-wait-closes-at-its-end
  (let [j (step (opened)
                {:event :admitted :at 200} {:event :attempt-started :at 210 :attempt (attempt 1 210)}
                {:event :attempt-ended :at 300 :n 1 :outcome {:ended :exited :exit 0} :report {:status :asked}}
                {:event :cancelled :at 900})
        row (job/accounting-row j {})]
    (is (= 600 (:held-ms row)) "asked, then cancelled: the whole wait for the person is held time")
    (is (= 100 (:queue-ms row)) "queued from its opening to its first admission")
    (is (= 800 (+ (:queue-ms row) (:held-ms row) (:running-ms row))) "the figures partition its span"))
  (let [j (step (opened)
                {:event :admitted :at 200} {:event :attempt-started :at 210 :attempt (attempt 1 210)}
                {:event :attempt-ended :at 300 :n 1 :outcome {:ended :exited :exit 0} :report {:status :asked}}
                {:event :resumed :at 400} {:event :starved :at 420} {:event :admitted :at 500}
                {:event :attempt-started :at 510 :attempt (attempt 2 510)}
                {:event :attempt-ended :at 600 :n 2 :outcome {:ended :exited :exit 0}
                 :report {:status :completed :output {}}})
        row (job/accounting-row j {})]
    (is (= 100 (:held-ms row)) "Held from its Hold to its resumption, no further")
    (is (= (+ 100 100) (:queue-ms row)) "Pending and Starved again after the Hold is queue wait")
    (is (= 500 (+ (:queue-ms row) (:held-ms row) (:running-ms row))) "the figures partition its span")))

(deftest an-exhausted-attempt-leaves-its-job-pending-for-the-next
  (let [j (step (opened)
                {:event :admitted :at 200} {:event :attempt-started :at 210 :attempt (attempt 1 210)}
                {:event :attempt-ended :at 300 :n 1 :outcome {:ended :exited :exit 1} :report {:status :exhausted}})]
    (is (= :pending (:state j)) "not terminal: the host refusing it says nothing of its work")
    (is (= [{:from 200 :to 300}] (:admissions j)) "its admission closed, so its budget stops running")
    (is (= :pending (:ended (first (:attempts j)))))
    (let [j (step j {:event :admitted :at 500} {:event :attempt-started :at 510 :attempt (attempt 2 510)}
                  {:event :attempt-ended :at 600 :n 2 :outcome {:ended :exited :exit 0}
                   :report {:status :completed :output {}}})
          row (job/accounting-row j {})]
      (is (= :succeeded (:state j)) "its next Attempt, of the same Job, ends it")
      (is (= 2 (:attempts row)) "one row, both Attempts in it")
      (is (= (+ 100 200) (:queue-ms row)) "the backoff is queue wait, not admitted time")
      (is (= 500 (+ (:queue-ms row) (:held-ms row) (:running-ms row))) "the figures partition its span"))))

(deftest usage-sums-consumption-and-keeps-the-largest-level
  (let [j (step (opened) {:event :admitted :at 200} {:event :cancelled :at 300})
        row (job/accounting-row j {:meters [{:attempt 1 :usage {:cpu-usec {:value 10 :partial false}
                                                                :mem-peak {:value 7 :partial false}}}
                                            {:attempt 2 :usage {:cpu-usec {:value 20 :partial false}
                                                                :mem-peak {:value 5 :partial false}}}]})]
    (is (= {:cpu-usec {:value 30 :partial false} :mem-peak {:value 7 :partial false}} (:usage row)))
    (is (= {:cpu-usec {:value 40 :partial false} :mem-peak {:value 7 :partial false}}
           (:usage (job/metered-row row {:usage {:cpu-usec {:value 10 :partial false}}})))
        "a late meter adds what it consumed")))

(deftest a-terminal-job-yields-one-row
  (let [j (step (opened :stage :design)
                {:event :admitted :at 200} {:event :attempt-started :at 210 :attempt (attempt 1 210)}
                {:event :attempt-ended :at 300 :n 1 :outcome {:ended :exited :exit 0} :report {:status :asked}}
                {:event :resumed :at 400} {:event :admitted :at 450}
                {:event :attempt-started :at 460 :attempt (attempt 2 460)}
                {:event :attempt-ended :at 500 :n 2 :outcome {:ended :exited :exit 0}
                 :report {:status :completed :output {}}})
        row (job/accounting-row j {:starved-ms 5
                                   :meters [{:attempt 1 :conversation "c" :tokens {"opus" {:input 10}}
                                             :usage {:mem-peak {:value 7 :partial false}}}
                                            {:attempt 2 :conversation "c" :tokens {"opus" {:input 3 :output 2}}
                                             :usage {:mem-peak {:value 5 :partial true}}}]
                                   :review {:loop "l" :round 1 :role :review-judge :attempt :first}})]
    (is (= {:job "j" :type :judge :owners [{:kind :job :id "parent"}] :stage :design :outcome :succeeded
            :requests [] :queue-ms 150 :starved-ms 5 :held-ms 100 :running-ms 150 :attempts 2
            :conversations {"c" {"opus" {:input 13 :output 2}}} :enclosures ["e"]
            :usage {:mem-peak {:value 7 :partial true}}
            :review {:loop "l" :round 1 :role :review-judge :attempt :first}}
           row)
        "both Attempts continued one conversation; usage is the larger, partial where either was")
    (is (= 400 (+ (:queue-ms row) (:held-ms row) (:running-ms row)))
        "queue, held and running time partition the span from its opening to its end")
    (is (= {"opus" {:input 13 :output 2}} (job/row-tokens row)))
    (is (= {"j/1" {"m" {:input 1}}} (job/conversations "j" [{:attempt 1 :tokens {"m" {:input 1}}}]))
        "an Attempt that recorded no conversation is counted under its own name"))
  (testing "a row folded before rows named their conversations reads as the tokens it carried"
    (is (= {"m" {:input 2}} (job/row-tokens {:tokens {"m" {:input 2}}}))))
  (is (thrown? clojure.lang.ExceptionInfo (job/accounting-row (opened) {}))))

(deftest the-memory-request-is-measured-once-five-rows-measured-it
  (let [jt  {:name :judge :input :any :output :any :executor :agent :timeouts {:budget 1}
             :requests [{:resource "memory" :amount 1000}] :enclosures [:systemd]}
        row (fn [v] {:job "x" :type :judge :owners [] :outcome :succeeded :requests [] :queue-ms 0
                     :starved-ms 0 :held-ms 0 :running-ms 0 :attempts 1 :tokens {}
                     :usage {:mem-peak {:value v :partial false}}})]
    (is (= {:resource "memory" :amount 1000} (job/measured-request jt (mapv row [1 2 3 4]))))
    (is (= {:resource "memory" :amount 95} (job/measured-request jt (mapv row (range 1 101)))))
    (is (= {:resource "memory" :amount 5} (job/measured-request jt (mapv row [1 2 3 4 5]))))))

(deftest a-downed-session-yields-one-session-row
  (let [row (job/session-row "nido/s" [{:kind :session :id "nido/s"}] {:tokens {"opus" {:output 3}} :up-ms 9})]
    (is (= :session (:type row)))
    (is (= "nido/s" (:session row)))
    (is (= 9 (:running-ms row)))
    (is (not (contains? row :unread)))
    (is (= "why" (:unread (job/session-row "nido/s" [] {:conversations {} :unread "why"}))))))

(deftest the-cpu-request-is-raised-by-five-partial-peaks-never-lowered
  (let [row (fn [v] {:usage {:cpu-pct {:value v :partial true}}})]
    (is (= {:resource "cpu" :amount 200} (job/cpu-request :fukan-check [])) "its JobType's static figure")
    (is (= {:resource "cpu" :amount 100} (job/cpu-request "landing" [])) "any other type: one core")
    (is (= {:resource "cpu" :amount 400} (job/cpu-request :test-suite (mapv row [900 900 900 900])))
        "four readings are too few")
    (is (= {:resource "cpu" :amount 484} (job/cpu-request :test-suite (mapv row (range 390 490))))
        "the 95th percentile of the peaks, partial as every macOS reading is")
    (is (= {:resource "cpu" :amount 400} (job/cpu-request :test-suite (mapv row [10 20 30 40 50])))
        "readings below the static figure never lower it: a partial peak is a lower bound")
    (is (= {:resource "cpu" :amount 200} (job/cpu-request :agent (mapv row (range 300 500))))
        "an agent requests its static figure whatever its peaks: it holds it through its model waits")
    (is (= {:resource "cpu" :amount 200} (job/cpu-request "review-fixer" (mapv row (range 300 500))))
        "a review fixer, named by a string, likewise")
    (doseq [t [:agent-call :review-judge :dispose :board-title]]
      (is (= {:resource "cpu" :amount 50} (job/cpu-request t (mapv row (range 100 300))))
          (str t " does little but wait on its model: half a core, whatever its peaks")))
    (is (= {:resource "cpu" :amount 100} (job/cpu-request :review (mapv row (range 100 300))))
        "a review loop waits on what it starts: one core, whatever its peaks")
    (is (= {:resource "cpu" :amount 200} (job/cpu-request :fukan-check (mapv row (range 800 1000))))
        "a fukan check too: its peak is a short burst of a run that uses far less")))

(deftest an-admission-the-gate-no-longer-covers-is-given-back-and-stops-its-budget
  ;; [waiting-spends-no-wall-clock-turn] [budget-counts-admitted-time]: an admitted Job whose
  ;; Attempt never began goes back to waiting, its admission closed and marked given back, so its
  ;; budget counts the time it was admitted and none of the wait after.
  (let [running (step (opened :timeouts {:budget 100})
                      {:event :admitted :at 10} {:event :attempt-started :at 10 :attempt (attempt 1 10)})
        back    (step running {:event :unadmitted :at 50})]
    (is (= :starved (:state back)))
    (is (empty? (:attempts back)) "the Attempt that never began is withdrawn")
    (is (= [{:from 10 :to 50 :given-back true}] (:admissions back)))
    (is (nil? (job/expired back 100000)) "its wait spends none of its budget")
    (let [again (step back {:event :admitted :at 100} {:event :attempt-started :at 100 :attempt (attempt 1 100)})]
      (is (= :running (:state again)))
      (is (nil? (job/expired again 159)) "40 admitted before, 59 now")
      (is (= :budget (job/expired again 160)) "the 40 it held before giving it back count")))
  (testing "only a running Job whose Attempt is live gives its admission back"
    (is (= {:refused :not-admitted} (job/transition (opened) {:event :unadmitted :at 110})))
    (is (= {:refused :not-admitted}
           (job/transition (step (opened) {:event :admitted :at 200}) {:event :unadmitted :at 210}))
        "admitted, no Attempt begun")))
