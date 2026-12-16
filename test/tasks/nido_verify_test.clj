(ns tasks.nido-verify-test
  (:require [babashka.fs]
            [clojure.test :refer [deftest is testing]]
            [nido.boot.jobs]
            [nido.platform.jj]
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
    (is (not (fails? r {:ns "b-test" :test "anything"}))
        "its namespace failing as a whole is not the named test reported failing")
    (is (fails? r {:ns "b-test" :test nil}) "a namespace whole fails when it failed as a whole")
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
    (testing "a commit where the namespace only failed to load is not where the named test first failed"
      (let [at (fn [c _]
                 (case c
                   ("c1" "c2") {:failing []}
                   ("c3" "c4") {:failing [{:ns "a-test" :test nil}]}
                   {:failing [t]}))]
        (is (= {:first-failing "c5"} (bisect range t at)))))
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

(deftest the-bisection-range-excludes-every-ancestor-of-the-green-base
  (let [revsets (atom [])]
    (with-redefs [tasks.nido-verify/jj-out (fn [_ & args] (swap! revsets conj (nth args 4)) "c\n")]
      (#'tasks.nido-verify/bisect-all "/co" "c" "b" [{:ns "x" :test "t"}] {})
      (is (= ["first_ancestors(c) ~ ::b"] @revsets)
          "the base may sit off the first-parent line, through a merge: all of its ancestors are excluded"))))

(deftest a-design-check-that-checked-nothing-is-undecided
  (let [answer (atom nil)]
    (with-redefs [nido.boot.jobs/command-runner (fn [_] (fn [_ _] @answer))]
      (reset! answer {:exit 0 :out "design:check ok · /tmp/x belongs to no registered project — nothing to check\n"})
      (is (= 2 (#'tasks.nido-verify/design-check! "/tmp/x")) "exit 0 for no project is no reading")
      (reset! answer {:exit 0 :out "design:check · fukan: /f @ abc\ndesign:check ok · nido stands up its declared design\n"})
      (is (= 0 (#'tasks.nido-verify/design-check! "/tmp/x")))
      (reset! answer {:exit 1 :out "design:check REFUSED · 1 violation of nido's declared design\n"})
      (is (= 1 (#'tasks.nido-verify/design-check! "/tmp/x"))))))

(deftest a-workspace-is-made-inside-the-checkout-where-it-is-ignored
  (is (= "/co/.cpcache/nido-verify" (#'tasks.nido-verify/workspace-root "/co"))))

(deftest the-sweep-forgets-and-removes-what-an-earlier-run-left
  (let [co     (str (babashka.fs/create-temp-dir {:prefix "sweep"}))
        root   (#'tasks.nido-verify/workspace-root co)
        left   (str (babashka.fs/path root "nido-verify-old"))
        forgot (atom [])]
    (babashka.fs/create-dirs (babashka.fs/path left "tree"))
    (with-redefs [tasks.nido-verify/jj-out (fn [_ & _] "default\nnido-verify-abc\nsession-x\n")
                  nido.platform.jj/jj!     (fn [_ & args] (swap! forgot conj (last args)) {:exit 0})]
      (#'tasks.nido-verify/sweep! co))
    (is (= ["nido-verify-abc"] @forgot) "only a verification's workspaces")
    (is (not (babashka.fs/exists? left)))))
