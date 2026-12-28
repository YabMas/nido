(ns nido.session.lifecycle-failure-test
  "A lifecycle start that throws is kept, and what the caller catches is still
   the failure it would have caught — plus the id of the record."
  (:require
   [babashka.fs :as fs]
   [clojure.test :refer [deftest is testing]]
   [nido.session.declared]
   [nido.session.failure]
   [nido.session.lifecycle :as lifecycle]
   [nido.session.state :as state]
   [nido.test.lifecycle :as tl]))

(defn- caught [f]
  (try (f) nil (catch Exception e e)))

(defn- with-session
  "Call `(f kept)` with `up` standing in for the container's bring-up and the kept failures in
   `kept`."
  [up f]
  (tl/with-session {:up up} (fn [_ {:keys [kept]}] (f kept))))

(def ^:private timed-out
  (fn [& _] (throw (ex-info "the app did not answer healthy" {:service "app" :outcome :timeout}))))

(deftest every-starting-verb-keeps-its-failure
  (doseq [[verb call] {:up      #(lifecycle/up! "feat" %)
                       :restart #(lifecycle/restart! "feat" %)
                       :reset   #(lifecycle/reset! "feat" %)}]
    (testing (name verb)
      (with-session timed-out
        (fn [kept]
          (let [e (caught #(call {:project "brian" :origin {:kind :run :run-id "R1"}}))]
            (is (= 1 (count @kept)) "exactly one record for one failed start")
            (is (= "the app did not answer healthy" (ex-message e))
                "the caller still reads the message it always read")
            (is (= {:service "app" :outcome :timeout :session-failure/id "F1"} (ex-data e))
                "the original ex-data survives, with the record's id added")
            (let [attempt (first @kept)]
              (is (= verb (:verb attempt)) "as the verb the caller asked for, whose start it is")
              (is (= {:kind :run :run-id "R1"} (:origin attempt))
                  "the caller's origin is what a restore will read")
              (is (= "brian--feat" (:instance-id attempt))))))))))

(deftest what-fails-between-a-reset-s-stop-and-its-start-is-kept
  ;; the session is stopped by then, and does not come back
  (with-session (constantly {:container "c"})
    (fn [kept]
      (with-redefs [nido.session.declared/release! (fn [& _] (throw (ex-info "the copy is in use" {})))]
        (let [e (caught #(lifecycle/reset! "feat" {:project "brian"}))]
          (is (= "F1" (:session-failure/id (ex-data e))))
          (is (= [:reset] (map :verb @kept))))))))

(deftest a-poisoned-worktree-not-the-session-s-own-is-refused-with-nothing-touched
  (tl/with-session {}
    (fn [_ {:keys [kept up]}]
      (let [f (fs/path (state/instance-state-dir (state/session-key "brian" "feat")) "work-kept.edn")]
        (fs/create-dirs (fs/parent f))
        (spit (str f) "{}")
        (with-redefs [nido.session.lifecycle/jj-worktree-poisoned? (constantly true)
                      nido.session.lifecycle/not-owned-why         (constantly "it is somebody else's")]
          (let [e (caught #(lifecycle/up! "feat" {:project "brian"}))]
            (is (= :not-owned (:reason (ex-data e))))
            (is (nil? (:session-failure/id (ex-data e))) "a refusal, not a failed start")))
        (is (fs/exists? f) "the record of an earlier destroy is still there")
        (is (= [[] []] [@kept @up]))))))

(deftest a-failure-is-kept-with-the-logs-its-services-write
  ;; A session's services log under its own state directory; the runtime a workstream's sessions
  ;; share has another id.
  (with-session timed-out
    (fn [kept]
      (caught #(lifecycle/up! "feat" {:project "brian" :runtime-key "ws-7"}))
      (is (= "brian--ws-7" (:instance-id (first @kept))))
      (is (= ["brian--feat" "brian--ws-7"] (:log-ids (first @kept)))))))

(deftest a-start-with-no-origin-is-a-persons
  (with-session timed-out
    (fn [kept]
      (caught #(lifecycle/up! "feat" {:project "brian"}))
      (is (= {:kind :person} (:origin (first @kept)))))))

(deftest a-refusal-before-the-start-keeps-nothing
  (with-session timed-out
    (fn [kept]
      (with-redefs [lifecycle/worktree-path (constantly "/nowhere/feat")]
        (is (some? (caught #(lifecycle/reset! "feat" {:project "brian"}))))
        (is (empty? @kept)
            "a reset of a session with no worktree is the caller told no, not a session that failed to come up")))))

(deftest a-failure-an-inner-start-kept-is-not-kept-twice
  (with-session (fn [& _] (throw (ex-info "inner" {:session-failure/id "F0"})))
    (fn [kept]
      (let [e (caught #(lifecycle/up! "feat" {:project "brian"}))]
        (is (empty? @kept))
        (is (= "F0" (:session-failure/id (ex-data e))))))))

(deftest an-unkept-failure-is-rethrown-as-it-was
  (with-session (fn [& _] (throw (java.io.IOException. "disk full")))
    (fn [_]
      (with-redefs [nido.session.failure/record! (constantly nil)]
        (let [e (caught #(lifecycle/up! "feat" {:project "brian"}))]
          (is (instance? java.io.IOException e)
              "when the record could not be written the caller gets its own exception, not a wrapper"))))))

(deftest a-start-that-returns-keeps-nothing
  (with-session (constantly {:container "c"})
    (fn [kept]
      (is (= "c" (:container (lifecycle/up! "feat" {:project "brian"}))))
      (is (empty? @kept)))))

(deftest an-unnameable-session-is-refused-not-kept
  (with-session (fn [& _] (throw (ex-info "the start must not be reached" {})))
    (fn [kept]
      (doseq [[name opts] [["teacher assistant contextual awerness" {}]
                           ["feat" {:branch "a|b"}]]]
        (let [e (caught #(lifecycle/up! name (assoc opts :project "brian")))]
          (is (= :invalid-session-name (:reason (ex-data e))) name)
          (is (nil? (:session-failure/id (ex-data e)))
              "a refusal carries no failure id")))
      (is (empty? @kept) "a name that can never start is never kept for a recovery to retry"))))

(deftest session-name-problem-admits-the-names-sessions-use
  (doseq [ok ["feat" "feat/x" "impl-br-5180-learning" "run-brian-triage-teacher-bugs-5d4dcccc" "v1.2_rc"]]
    (is (nil? (lifecycle/session-name-problem ok)) ok))
  (doseq [bad ["teacher assistant" "" "-x" ".x" "a..b" "a//b" "a/" "a." "a|b" "it's" nil]]
    (is (some? (lifecycle/session-name-problem bad)) (pr-str bad))))
