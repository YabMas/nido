(ns nido.session.lifecycle-lock-test
  "Lifecycle verbs on one session never overlap. Two overlapping verbs act on one container and
   one copy of each of its project's services, so the first one's stop or release would land
   under the second's up."
  (:require
   [babashka.fs :as fs]
   [babashka.process :as p]
   [clojure.test :refer [deftest is testing]]
   [nido.platform.lock :as lock]
   [nido.session.engine :as engine]
   [nido.session.lifecycle :as lifecycle]
   [nido.session.run-link]
   [nido.session.service-job]
   [nido.session.state]
   [nido.test.lifecycle :refer [lock-name with-session]]))

(defn- overlapping
  "Run `a` and `b` on two threads, each bring-up taking 150 ms, and answer the most bring-ups
   that ever ran at once."
  [a b]
  (let [inside (atom 0) most (atom 0)]
    (with-session {:up (fn [_]
                         (swap! most max (swap! inside inc))
                         (Thread/sleep 150)
                         (swap! inside dec)
                         {:container "c"})}
      (fn [_ _]
        (let [fa (future (a)) fb (future (b))]
          @fa @fb)))
    @most))

(deftest overlapping-verbs-in-one-process-run-one-after-the-other
  (is (= 1 (overlapping #(lifecycle/up! "feat" {:project "brian"})
                        #(lifecycle/restart! "feat" {:project "brian"})))))

(deftest two-starts-of-one-session-under-different-keys-run-one-at-a-time
  (is (= 1 (overlapping #(lifecycle/up! "feat" {:project "brian" :runtime-key "ws-1"})
                        #(lifecycle/up! "feat" {:project "brian" :runtime-key "ws-2"})))
      "the session's own lock holds whatever runtime each start names"))

(deftest a-verb-another-process-holds-is-waited-for-then-refused
  (let [other (p/process ["sleep" "30"])]
    (try
      (with-session {:up (fn [_] (throw (ex-info "must not start" {})))}
        (fn [_ {:keys [kept up]}]
          (fs/create-dirs (lock/locks-dir))
          (spit (str (fs/path (lock/locks-dir) (str lock-name ".lock")))
                (pr-str {:pid (.pid (:proc other)) :label "reset brian--feat"}))
          (with-redefs [nido.session.lifecycle/session-wait-ms 50]
            (let [e (try (lifecycle/up! "feat" {:project "brian"}) nil
                         (catch Exception e e))]
              (is (re-find #"Could not acquire lock" (str (ex-message e))))
              (is (empty? @up))
              (is (empty? @kept)
                  "being refused the lock is the caller told no, not a failed start")))))
      (finally (p/destroy other)))))

(deftest a-nested-verb-keeps-the-outer-hold
  (testing "restart! composes up!; the file lock must still be held when the bring-up runs"
    (let [held-at-start (atom nil)]
      (with-session {:up (fn [_] (reset! held-at-start (lock/holder lock-name)) {:container "c"})}
        (fn [_ _]
          (lifecycle/restart! "feat" {:project "brian"})
          (is (some? @held-at-start))
          (is (nil? (lock/holder lock-name))))))))

(deftest a-restart-keeps-what-the-stop-removes
  (testing "the run link and profile are read before the stop and handed to the start"
    (let [lite {:services [:app] :worktree {:strategy :jj}}
          seen (atom nil)]
      (with-session {}
        (fn [_ {:keys [down]}]
          (with-redefs [nido.session.run-link/run-dir   (fn [_] (when (empty? @down) "/runs/r1"))
                        engine/read-profile-for-session (fn [_ _] (when (empty? @down) lite))
                        nido.session.lifecycle/bring-up! (fn [_ profile opts] (reset! seen [profile opts]) {})]
            (lifecycle/restart! "feat" {:project "brian" :runtime-key "ws-1"}))
          (is (= lite (first @seen)) "a lite session does not come back with every service")
          (is (= "/runs/r1" (:run-dir (second @seen))) "the Run link the stop removes is kept"))))))

(deftest a-reset-releases-the-sessions-copies-between-its-stop-and-its-up
  (with-session {}
    (fn [_ {:keys [down release up]}]
      (lifecycle/reset! "feat" {:project "brian"})
      (is (= 1 (count @down)) "its container is stopped first")
      (is (= [["feat" (:state-dir (first @up))]] @release)
          "its copies, recorded in its own state directory, are released")
      (is (= 1 (count @up)) "and it comes up again, with fresh ones"))))

(deftest a-down-is-committed-before-the-container-stops
  (with-session {}
    (fn [wt {:keys [downs down]}]
      (lifecycle/up! "feat" {:project "brian"})
      (lifecycle/down! "feat" {:project "brian"})
      (is (= 1 (count @downs)) "the Session's down is committed, so its chat is metered")
      (is (= 1 (count @down)))
      (is (not (contains? (nido.session.state/read-registry) wt)) "and it reads down"))))

(deftest a-down-the-core-did-not-take-still-stops-the-container
  (with-session {}
    (fn [_ {:keys [down]}]
      (with-redefs [nido.session.service-job/commit-down! (fn [& _] {:answer :unreachable :cause "no core"})]
        (lifecycle/down! "feat" {:project "brian"}))
      (is (= 1 (count @down)) "a session's container is the person's to stop, whatever the core holds"))))

(deftest a-reset-whose-down-the-core-did-not-commit-touches-nothing
  (with-session {}
    (fn [wt {:keys [down release up]}]
      (lifecycle/up! "feat" {:project "brian"})
      (with-redefs [nido.session.service-job/commit-down! (fn [& _] {:answer :unreachable :cause "no core"})]
        (let [e (try (lifecycle/reset! "feat" {:project "brian" :force true}) nil
                     (catch clojure.lang.ExceptionInfo e e))]
          (is (= :down-not-committed (:reason (ex-data e))))
          (is (re-find #"no core.*run the reset again" (str (ex-message e))) "it says why and what to do")))
      (is (empty? @down) "its container runs on")
      (is (empty? @release) "its copies stay")
      (is (= 1 (count @up)))
      (is (contains? (nido.session.state/read-registry) wt)))))

(deftest a-restart-whose-down-the-core-did-not-commit-goes-on
  (with-session {}
    (fn [_ {:keys [down up]}]
      (with-redefs [nido.session.service-job/commit-down! (fn [& _] {:answer :unreachable :cause "no core"})]
        (lifecycle/restart! "feat" {:project "brian"}))
      (is (= [1 1] [(count @down) (count @up)])))))
