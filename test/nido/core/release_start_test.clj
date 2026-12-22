(ns nido.core.release-start-test
  (:require [clojure.test :refer [deftest is]]
            [nido.core.release :as release]
            [nido.core.turn :as turn]
            [nido.platform.launch :as launch]))

(deftest a-start-hands-the-executor-a-job-running-on-a-closed-workstream
  ;; A landing job's own land:record closes its workstream while the job still runs; a start
  ;; that took back only open workstreams left that job reading running forever.
  (let [wss [{:ws "open-idle"      :state {:closed? false :jobs {"t" {:status :completed :attempt 1 :exited 1}}}}
             {:ws "open-running"   :state {:closed? false :jobs {"t" {:status :running :attempt 1}}}}
             {:ws "closed-running" :state {:closed? true  :jobs {"t" {:status :completed :attempt 1 :exited 1}
                                                                  "u" {:status :running :attempt 1}}}}
             {:ws "closed-idle"    :state {:closed? true  :jobs {}}}]]
    (is (= ["open-running" "closed-running"] (map :ws (#'release/with-awaited-attempts wss))))))

(def ^:private wss
  [{:ws "brian/a" :state {:units {"u" {:id "u" :status :open :session {:status :ready :cwd "/w/u"}}
                                  "v" {:id "v" :status :open :session {:status :failed}}
                                  "f" {:id "f" :status :finished :session {:status :ready :cwd "/w/f"}}}}}
   {:ws "brian/b" :state {:closed? true
                          :units {"x" {:id "x" :status :open :session {:status :ready :cwd "/w/x"}}}}}])

(deftest a-host-boot-loses-every-ready-session-of-an-open-unit
  (is (= [{:key "boot/B2/brian/a/u" :ws "brian/a" :command {:command :record-session-lost :unit "u"}}]
         (release/sessions-lost "B2" wss))))

(deftest the-boot-is-accounted-for-once
  (let [f (java.io.File/createTempFile "host-boot" ".edn")
        sent (atom [])
        submit (fn [c] (swap! sent conj c) (doto (promise) (deliver {:events []})))]
    (try
      (.delete f)
      (with-redefs-fn {#'release/host-boot-id (constantly "B1")}
        #(#'release/account-for-boot! f submit wss))
      (is (empty? @sent) "a home with no boot recorded assumes nothing")
      (with-redefs-fn {#'release/host-boot-id (constantly "B1")}
        #(#'release/account-for-boot! f submit wss))
      (is (empty? @sent) "nor does a start within the same boot")
      (with-redefs-fn {#'release/host-boot-id (constantly "B2")}
        #(#'release/account-for-boot! f submit wss))
      (is (= ["boot/B2/brian/a/u"] (map :key @sent)) "a start after a host boot records the loss")
      (is (= "B2" (:id (read-string (slurp f)))))
      (finally (.delete f)))))

(deftest a-start-hands-the-executor-a-job-the-store-cancelled-until-it-has-exited
  ;; A store-cancelled run lives on until its process ends; a start that took back only running
  ;; jobs left it unwatched, and its stuck mark standing forever.
  (let [wss [{:ws "cancelled-live"   :state {:jobs {"t" {:status :cancelled :ended-by :takeover :attempt 1}}}}
             {:ws "cancelled-exited" :state {:jobs {"t" {:status :cancelled :ended-by :takeover :attempt 1 :exited 1}}}}
             {:ws "deadline"         :state {:jobs {"t" {:status :cancelled :attempt 1 :exited 1}}}}]]
    (is (= ["cancelled-live"] (map :ws (#'release/with-awaited-attempts wss))))))

;; ── the start sweep ──────────────────────────────────────────────────────────

(deftest the-sweep-takes-only-what-nothing-claims
  (let [tree {10 [11 12] 20 [21] 30 [] 40 [41] 50 []}]
    (is (= [30 50]
           (release/leftovers {:own 10 :in-cgroup [10 11 12 20 21 30 40 41 50]
                               :claimed [20 40] :descendants #(get tree % [])}))
        "the core and its children, a running run's wrapper and a live session's service with
         theirs are spared; the rest — a renderer, a stale shell — are taken")
    (is (= [] (release/leftovers {:own 10 :in-cgroup [10] :claimed [] :descendants (constantly [])})))))

(deftest a-live-sessions-services-and-every-cluster-are-claimed
  (let [home (str (java.nio.file.Files/createTempDirectory "sweep-home" (make-array java.nio.file.attribute.FileAttribute 0)))
        put! (fn [rel s] (let [f (java.io.File. (str home "/" rel))] (.mkdirs (.getParentFile f)) (spit f s)))]
    (put! "state/brian--a/session.edn" (pr-str {:service-states {:repl {:pid 101 :pid-file "x"} :pg {}}
                                               :member-states {"/w" {:local-edn {:path "p"}}}}))
    (put! "state/brian--b/session.edn" "not edn {")
    (put! "state/brian--c/worktree.edn" (pr-str {:pid 999}))
    (put! "state/brian--c/pg-data/postmaster.pid" "202\n/data\n")
    (put! "shared/brian/pg-data/postmaster.pid" "303\n/data\n")
    (put! "test-pg/brian/pg-data/postmaster.pid" "404\n/data\n")
    (is (= #{101 202 303 404} (release/session-claimed-pids home))
        "a record's service pids and every postmaster; a down session's worktree.edn claims nothing")
    (is (= {101 {:kind :service :parts ["brian--a" "repl"]}
            202 {:kind :pg :parts ["state" "brian--c"]}
            303 {:kind :pg :parts ["shared" "brian"]}
            404 {:kind :pg :parts ["test-pg" "brian"]}}
           (release/session-claims home))
        "each claimed root with the owner its claiming record names")))

(deftest a-core-outside-its-unit-sweeps-nothing
  ;; This JVM is no nido-core.service: its cgroup is a test runner's, which the sweep must never take.
  (is (nil? (release/sweep! {:home "/nonexistent"} []))))

(deftest an-attempt-s-end-is-metered-from-its-conversation-s-transcript
  ;; [every-attempt-is-metered]
  (let [sent   (atom nil)
        reads  (atom [])
        state  {:jobs {"j" {:launch {:attempt 2 :at 200 :executor-state {:conversation "c2"}}
                            :machine {:attempts [{:started-at 100 :executor-state {:conversation "c1"}}
                                                 {:started-at 200 :executor-state {:conversation "c2"}}]}}}}
        submit (#'release/transcript-metered #(reset! sent %) {"ws" state}
                                             (fn [conv since] (swap! reads conj [conv since])
                                               (case conv "none" nil "quiet" {} {"m" {:output 7}})))
        ended  (fn [cmd] {:ws "ws" :key "k" :command (merge {:command :record-outcome :job "j"} cmd)})]
    (submit (ended {:attempt 2 :measured {:tokens {"m" {:output 1}}}}))
    (is (= {"m" {:output 7}} (get-in @sent [:command :measured :tokens])) "the transcript's count, not the executor's")
    (submit (ended {:attempt 1 :measured {:tokens {}}}))
    (is (= ["c1" 100] (last @reads)) "a late report of an earlier Attempt reads its own conversation from its own start")
    (submit (ended {:attempt 2 :measured {:conversation "none" :tokens {"m" {:output 1}}}}))
    (is (= {"m" {:output 1}} (get-in @sent [:command :measured :tokens]))
        "where the host holds no transcript, the executor's read stands")
    (submit (ended {:attempt 2 :measured {:conversation "quiet" :tokens {"m" {:output 1}}}}))
    (is (= {} (get-in @sent [:command :measured :tokens]))
        "a transcript held that spent nothing since the start is the count, not the executor's read")
    (submit {:ws "ws" :key "k2" :command {:command :open-job :job "x"}})
    (is (= {:command :open-job :job "x"} (:command @sent)) "a command that reports no end is passed on as it is")))

(deftest an-attempt-s-record-sent-again-is-answered-as-it-was-committed
  ;; [commands-are-keyed]: what the gate says at the second sending changes nothing.
  (let [recorded (atom {})
        handed   (atom 0)
        admits?  (atom true)
        submit   (#'release/attempt-awaited
                  (fn [{:keys [key]}]
                    (doto (promise)
                      (deliver (get (swap! recorded update key #(or % {:events [{:event :attempt-recorded :at 1}] :position 7}))
                                    key))))
                  (fn [& _] (swap! handed inc))
                  (fn [& _] (when-not @admits? (throw (ex-info "the gate did not admit it" {}))))
                  #(contains? @recorded %))
        send!    (fn [k] @(submit {:key k :ws "p/w" :command {:command :record-attempt :job "j" :attempt 1
                                                              :enclosure "e1"}}))
        first-o  (send! "attempt/p/w/j/1")]
    (is (= 7 (:position first-o)))
    (reset! admits? false)
    (is (= first-o (send! "attempt/p/w/j/1")) "answered with what its first sending committed")
    (is (= 1 @handed) "and its lease is not handed off again")
    (is (= :not-admitted (get-in (send! "attempt/p/w/j2/1") [:refused :reason]))
        "a key never decided still waits on the gate")
    (is (= ["attempt/p/w/j/1"] (keys @recorded)))))

(deftest an-attempt-from-before-the-factory-design-is-classified-on-what-its-run-directory-kept
  ;; [start-is-recovery-ends-running-turns]
  (let [retired (fn [files]
                  (let [dir  (.toFile (java.nio.file.Files/createTempDirectory
                                       "nido-legacy-run-" (make-array java.nio.file.attribute.FileAttribute 0)))
                        sent (atom nil)]
                    (doseq [[n content] files] (spit (java.io.File. dir n) content))
                    (#'turn/retire-legacy! {:submit #(reset! sent %)} "p/w" {:id "j" :attempt 1} dir)
                    (:command @sent)))
        gone    {:reason :launcher-gone :legacy true}
        ;; a process group no process leads: the Attempt's tree has ended
        gone-pid "99999999"]
    (is (= {:command :record-outcome :job "j" :attempt 1 :outcome :failed :detail gone :actions-unknown? true}
           (retired {"pid" gone-pid "err" "" "pid-refusals" "0"}))
        "nothing kept shows a refusal: its launcher is gone")
    (is (= {:reason :resource-exhausted :was gone}
           (select-keys (:detail (retired {"pid" gone-pid "err" "fork: Resource temporarily unavailable"})) [:reason :was]))
        "its stderr shows the host refused it")
    (is (= {:reason :resource-exhausted :was gone :pid-refusals 3}
           (select-keys (:detail (retired {"pid" gone-pid "pid-refusals" "3"})) [:reason :was :pid-refusals]))
        "so do the forks refused it")
    (is (nil? (retired {"pid" "not a pid"}))
        "a pid file it cannot read records nothing: the Attempt may still run, so the next pass ends it")
    (is (nil? (retired {"err" ""}))
        "nor does a missing one")))

(deftest a-legacy-attempt-whose-probe-is-refused-is-not-recorded
  ;; [start-is-recovery-ends-running-turns]: only "no such process" proves its group gone — a
  ;; probe refused (EPERM) exits nonzero while the group lives, so it is neither taken as gone nor
  ;; recorded failed, and the next pass tries again
  (let [dir   (.toFile (java.nio.file.Files/createTempDirectory
                        "nido-legacy-eperm-" (make-array java.nio.file.attribute.FileAttribute 0)))
        sent  (atom nil)
        calls (atom [])]
    (spit (java.io.File. dir "pid") "4242")
    (with-redefs [launch/call! (fn [argv _]
                                 (swap! calls conj argv)
                                 {:exit 1 :out "" :err "kill: (-4242) - Operation not permitted"})]
      (is (false? (#'turn/retire-legacy! {:submit #(reset! sent %)} "p/w" {:id "j" :attempt 1} dir))))
    (is (nil? @sent) "nothing is recorded while its group may still run")
    (is (= [["kill" "-0" "--" "-4242"]] @calls)
        "a probe that cannot answer ends the pass: it is not read as the group gone")))

(deftest a-group-is-gone-only-on-esrch
  ;; [start-is-recovery-ends-running-turns]: the probe's own rule, alone
  (let [answer (fn [r] (with-redefs [launch/call! (fn [_ _] r)] (#'turn/group-gone? "-4242")))]
    (is (true? (answer {:exit 1 :out "" :err "kill: (-4242) - No such process"})))
    (is (false? (answer {:exit 0 :out "" :err ""})) "a group that answers lives")
    (is (thrown? Exception (answer {:exit 1 :out "" :err "kill: (-4242) - Operation not permitted"}))
        "EPERM is no answer")
    (is (thrown? Exception (answer {:timed-out true})))
    (is (thrown? Exception (answer {:not-started true :message "x"})))
    (is (true? (#'turn/group-gone? "-99999999")) "a real probe of a group long gone")))

(deftest a-legacy-attempt-not-yet-ended-is-tried-again-with-no-commit-to-bring-it
  ;; [start-is-recovery-ends-running-turns]: a pass that could not end it leaves the Job running,
  ;; and the executor's own next pass ends it, whether or not another change reaches the stream
  (let [root   (.toFile (java.nio.file.Files/createTempDirectory
                         "nido-legacy-root-" (make-array java.nio.file.attribute.FileAttribute 0)))
        rdir   (java.io.File. root "p%2Fw/j/run-1")
        sent   (atom [])
        runner (turn/start {:root (str root) :executors {} :submit (fn [c] (swap! sent conj c)
                                                                      (doto (promise) (deliver {:events []})))
                            :check-ms 50 :settle-ms 50})
        state  {:jobs {"j" {:id "j" :status :running :attempt 1}}}]
    (try
      (.mkdirs rdir)
      (spit (java.io.File. rdir "launched") "100")
      (turn/changed! runner [{:ws "p/w" :state state}])
      (Thread/sleep 200)
      (is (empty? @sent) "with no pid read, nothing is recorded")
      (spit (java.io.File. rdir "pid") "99999999")
      (Thread/sleep 400)
      (is (= [{:command :record-outcome :job "j" :attempt 1 :outcome :failed
               :detail {:reason :launcher-gone :legacy true} :actions-unknown? true}]
             (distinct (map :command @sent)))
          "once its pid reads and its group is gone, its next pass records it failed")
      (finally (turn/stop! runner)))))
