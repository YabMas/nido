(ns tasks.nido-verify-test
  (:require [clojure.test :refer [deftest is testing]]
            [nido.boot.jobs]
            [nido.platform.verdict]
            [tasks.nido-verify]))

(def ^:private judge #'tasks.nido-verify/judge)
(def ^:private fails? #'tasks.nido-verify/fails?)
(def ^:private bisect #'tasks.nido-verify/bisect)

(deftest green-only-when-both-pass
  (is (= {:verdict :green} (judge nil 0 0)))
  (is (= :red (:verdict (judge nil 1 0))) "the suite failed")
  (is (= :red (:verdict (judge nil 0 1))) "the design check found a violation")
  (is (= :red (:verdict (judge nil 2 0))) "a suite that ran to a non-zero exit")
  (testing "undecided, saying why"
    (is (= :undecided (:verdict (judge "no workspace" nil nil))))
    (is (= "no workspace" (:why (judge "no workspace" nil nil))))
    (is (= :undecided (:verdict (judge nil nil 0))) "the suite did not run to an exit")
    (is (= :undecided (:verdict (judge nil 0 2))) "the design check could not decide")
    (is (string? (:why (judge nil 0 nil))))))

(deftest a-report-names-a-test-or-its-namespace-failing
  (let [r {:failing [{:ns "a-test" :test "t1"} {:ns "b-test" :test nil}]}]
    (is (fails? r {:ns "a-test" :test "t1"}))
    (is (not (fails? r {:ns "a-test" :test "t2"})))
    (is (fails? r {:ns "b-test" :test "anything"}) "its namespace failed as a whole")
    (is (fails? r {:ns "a-test" :test nil}) "a namespace whole fails when any of its tests does")
    (is (not (fails? r {:ns "c-test" :test nil})))
    (is (not (fails? nil {:ns "a-test" :test "t1"})))))

(deftest bisection-finds-the-transition
  (let [range ["c1" "c2" "c3" "c4" "c5" "c6"]
        t     {:ns "a-test" :test "t"}
        runs  (atom [])
        at    (fn [first-bad]
                (fn [c ns]
                  (swap! runs conj [c ns])
                  (if (>= (.indexOf range c) (.indexOf range first-bad))
                    {:failing [t]}
                    {:failing []})))]
    (doseq [first-bad range]
      (reset! runs [])
      (is (= {:first-failing first-bad} (bisect range t (at first-bad))) first-bad)
      (is (every? #(= "a-test" (second %)) @runs) "each run runs only the test's namespace")
      (is (not (some #{["c6" "a-test"]} @runs)) "the red commit is known to fail and not run again"))
    (testing "a single commit after the green base is it"
      (is (= {:first-failing "c1"} (bisect ["c1"] t (fn [& _] (throw (ex-info "not run" {})))))))
    (testing "a bisection run that did not run to an exit says why"
      (is (:unbisected (bisect range t (fn [_ _] {:failed "did not run to an exit"})))))))

(deftest a-red-verdict-says-when-its-suite-named-no-failure
  (let [why #'tasks.nido-verify/red-why]
    (is (re-find #"exited 1 naming no failing test.*bb shard 1/1"
                 (why {:exit 1 :design 0
                       :report {:exit 1 :failing []
                                :children [{:child "bb shard 1/1" :exit 1 :unnamed-failure true}]}})))
    (is (re-find #"wrote no report" (why {:exit 1 :design 0 :report nil})))
    (is (nil? (why {:exit 1 :design 0 :report {:exit 1 :failing [{:ns "a" :test "t"}]
                                               :children [{:child "x" :exit 1 :unnamed-failure false}]}}))
        "failing tests named, nothing more to say")))

(deftest a-job-ended-without-an-exit-is-no-exit
  (with-redefs [nido.boot.jobs/command-runner (fn [_] (fn [_ _] {:exit -1 :err "its Job ended cancelled"}))]
    (is (nil? (#'tasks.nido-verify/run-job! :test-suite "/tmp" {} ["bb"])))))

(deftest the-green-base-is-read-over-every-ancestor
  (let [revsets (atom [])]
    (with-redefs [tasks.nido-verify/jj-out (fn [_ & args] (swap! revsets conj (nth args 3)) "b\nc\n")
                  nido.platform.verdict/verdict-of (fn [c] (when (= "c" c) {:verdict :green}))]
      (is (= "c" (#'tasks.nido-verify/green-base "/co" "a")))
      (is (= ["::a ~ a"] @revsets)))))

(deftest a-workspace-is-forgotten-when-the-process-is-ended
  (let [ran (atom 0)
        f   (#'tasks.nido-verify/on-shutdown! #(swap! ran inc))]
    (f) (f)
    (is (= 1 @ran) "run once, and its hook unregistered")))
