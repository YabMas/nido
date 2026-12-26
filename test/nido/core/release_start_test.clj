(ns nido.core.release-start-test
  (:require [babashka.fs :as fs]
            [clojure.test :refer [deftest is testing]]
            [nido.core.domain :as d]
            [nido.core.policy]
            [nido.core.release :as release]
            [nido.core.turn :as turn]
            [nido.platform.launch :as launch]
            [nido.platform.runtime]))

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

(deftest a-recoverys-turn-is-granted-the-sessions-its-unit-of-work-names
  ;; r3-sessions I1: a recovery's turn may reset or destroy the sessions its cause failed to start,
  ;; which belong to other workstreams; the start-failures source names them in the payload
  (let [sessions #'release/state-sessions]
    (is (= #{"brian/recover-1a2b" "brian/feat-a" "fukan/x"}
           (sessions {:unit-of-work {:id "r" :payload {:sessions "brian/feat-a,fukan/x"}}
                      :units {"u" {:id "u" :project "brian" :session {:name "recover-1a2b"}}}})))
    (is (= #{"brian/impl-1"} (sessions {:units {"u" {:id "u" :project "brian" :session {:name "impl-1"}}}}))
        "a workstream: its units' sessions alone")
    (is (= #{} (sessions {:unit-of-work {:id "n" :payload {:title "no sessions named"}}})))))

(deftest only-a-refusal-the-store-names-keeps-a-core-from-trying-again
  ;; r11-core 4: a full disk under the open parked the core for good, saying its store refused it
  (is (release/store-refusal? (ex-info "never migrated" {:refused :unmigrated})))
  (is (release/store-refusal? (ex-info "cannot fold" {:refused :unfoldable} (IllegalArgumentException. "No matching clause: :x"))))
  (is (release/store-refusal? (ex-info "a per-group store" {:murmur/rule :store-in-log})))
  (is (not (release/store-refusal? (java.io.IOException. "No space left on device"))))
  (is (not (release/store-refusal? (ex-info "disk I/O error" {})))))

(deftest the-pass-before-the-core-serves-removes-and-stops-no-session
  ;; an ended workstream whose session is still up: its down and its removal are both owed
  (let [step   (fn [s c] (let [[s' _ r] (d/step s c)] (assert (nil? r) (pr-str r)) s'))
        st     (reduce step d/empty-state
                       [{:command :open-unit :unit "u" :project "p" :goal "g"}
                        {:command :record-provision-outcome :unit "u" :attempt "a" :want :up :outcome :done :cwd "/w/u"}
                        {:command :close-workstream :stop? true}])
        calls  (atom [])
        {:keys [before-serving serving]}
        (#'release/reaper-passes
         {:states (constantly {"p/w" st}) :submit (fn [_] (doto (promise) (deliver {:events []})))
          :alive? (constantly false) :live (constantly {:live #{}}) :exited (constantly {:exited #{}}) :retry-ms 1
          :remove! (fn [a] (swap! calls conj [:remove (:unit a)])
                     {:key "k" :ws "p/w" :command {:command :record-provision-outcome :unit "u" :attempt (:attempt a)
                                                   :want :destroyed :outcome :done}})
          :stop! (fn [a] (swap! calls conj [:stop (:unit a)]) {:stopped true :session nil})})]
    (is (seq (d/sessions-owed st)) "it owes one")
    (before-serving (constantly false))
    (is (= [] @calls))
    (serving)
    (is (seq @calls) "the next one makes what is owed")))

(deftest the-upgrade-the-landings-owe-runs-once-and-is-not-repeated-at-once
  (let [core    (java.nio.file.Files/createTempDirectory "upgrade-port" (make-array java.nio.file.attribute.FileAttribute 0))
        started (atom []) up? (atom true)
        owed    {:commit "0123456789abcdef"}
        port    #(#'release/upgrade-port {:core (.toFile core)} %)]
    (with-redefs [nido.platform.runtime/start-landing-upgrade! (fn [_ req] (swap! started conj req) {:started "0123456789ab" :dir "/d"})
                  nido.platform.runtime/verb-running? (fn [id] (and @up? (= "0123456789ab" id)))]
      (let [{:keys [running? start! ended]} (port :upgrade)]
        (is (= [false nil] [(running? owed) (ended)]) "none was started yet")
        (start! owed)
        (is (= [{:commit "0123456789ab" :run :upgrade}] @started))
        (is (true? (running? {:commit "fedcba9876543210"})) "one runs, whatever commit it is for")
        (is (true? ((:running? (port :upgrade)) owed)) "a core that starts in the middle of it leaves it alone")
        (is (nil? (ended)) "what runs has not ended")
        (reset! up? false)
        (is (false? (running? owed)))
        (is (= ["0123456789ab" "it ended without saying how it went"] ((juxt :commit :words) ((:ended (port :upgrade)))))
            "ended: a core started since reads the same run, to count it")
        (testing "one whose verb said how it went is no try nobody told of: only one that said nothing is"
          (doseq [run [:upgrade :prepare], [exit told?] [[0 true] [@#'release/stays-owed-exit true] [1 false] [124 false] [nil false]]]
            (with-redefs [nido.platform.runtime/verb-exit (constantly exit)]
              ((:start! (port run)) owed)
              (is (= told? (nil? ((:ended (port run))))) (str run " that exited " exit))))))
      (testing "a run that only reads main for an unanswered push withholds no upgrade"
        (reset! up? true)
        ((:start! (port :settle)) owed)
        (is (= {:commit "0123456789ab" :run :settle} (last @started)))
        (reset! up? false)
        (is (true? ((:running? (port :settle)) owed)) "nor is it repeated at once for the same push")
        (with-redefs [nido.core.policy/of (constantly -1)]
          (is (false? ((:running? (port :settle)) owed)) "but after its wait"))
        (is (false? ((:running? (port :upgrade)) {:commit "fedcba9876543210"})))))
    (testing "one that makes the board's data is a run of its own, and what did not start says it was the making"
      (reset! up? false)
      (with-redefs [nido.platform.runtime/start-landing-upgrade! (fn [_ req] (swap! started conj req) {:refused "no settings"})]
        (let [{:keys [start! ended]} (port :prepare)]
          ((:start! (port :prepare)) owed)
          (is (= {:commit "0123456789ab" :run :prepare} (last @started)))
          (is (= "the board's data could not be prepared: it did not start: no settings" (:words (ended))))
          (is (not= (:words (ended)) (:words ((:ended (port :upgrade)))))))))
    (testing "a run whose file cannot be written is counted all the same, or the queue would wait for ever"
      (let [full (java.io.File/createTempFile "upgrade-port" "")
            _    (.delete full)
            _    (.mkdirs full)
            ;; a file where the runs' directory belongs: nothing can be written under it
            _    (spit (java.io.File. full "landing-upgrades") "")
            {:keys [running? start! ended]} (#'release/upgrade-port {:core full} :upgrade)]
        (doseq [[answer up words] [[{:refused "no settings"} false #"it did not start: no settings; and its record could not be written: .+"]
                                   [{:started "0123456789ab"} true #"it ended without saying how it went; and its record .+"]]]
          (with-redefs [nido.platform.runtime/start-landing-upgrade! (constantly answer)
                        nido.platform.runtime/verb-running? (fn [_] @up?)]
            (reset! up? up)
            (start! owed)
            (is (= up (running? owed)))
            (is (= up (nil? (ended))))
            (reset! up? false)
            (is (= "0123456789ab" (:commit (ended))))
            (is (re-matches words (:words (ended))))))
        (with-redefs [nido.platform.runtime/start-landing-upgrade! (fn [& _] (throw (java.io.IOException. "No space left on device")))]
          (start! owed)
          (is (re-find #"it did not start: No space left on device" (:words (ended)))))))
    (with-redefs [nido.platform.runtime/start-landing-upgrade! (constantly {:refused "no settings"})]
      (let [{:keys [running? start! ended]} (port :upgrade) other {:commit "aaaaaaaaaaaaaaaa"}]
        (start! other)
        (is (false? (running? other)))
        (is (= ["aaaaaaaaaaaa" "it did not start: no settings"] ((juxt :commit :words) (ended)))
            "one the runtime would not start is kept too, with why, so it is counted")
        (is (= [nil true] (for [alone? [false true]]
                            (do (start! {:commit "bbbbbbbbbbbbbbbb" :dashboard-only alone?})
                                (Thread/sleep 2)
                                (:dashboard-only (read-string (slurp (last (sort (filter #(.isFile ^java.io.File %) (file-seq (.toFile core)))))))))))
            "and which services it was to move, which no output of its own says")))))

(deftest a-core-s-word-on-its-readings-is-told-by-its-mark-and-never-its-pid
  ;; two cores in containers of their own both run as pid 1
  (let [home (str (fs/create-temp-dir {:prefix "nido-mark"})) core (str home "/core")
        ps   {:home home :core core :release-file (str core "/release.edn") :rev "r2"}
        says (fn [release derivation]
               (spit (str core "/release.edn") (pr-str release))
               (if derivation (spit (str core "/derivation.edn") (pr-str derivation)) (fs/delete-if-exists (str core "/derivation.edn")))
               (release/readings-refusal ps 0))
        silent "release r2 did not say within 0 s whether it has the board's data"
        new  {:rev "r2" :pid 1 :mark "new"}]
    (try
      (fs/create-dirs core)
      (is (nil? (says new {:pid 1 :mark "new" :state :running :making? false})))
      (is (= "release r2 had to make the board's data again" (says new {:pid 1 :mark "new" :state :catching-up :making? true})))
      (is (= "release r2 could not open the board's data: it broke" (says new {:pid 1 :mark "new" :state :failed :failure {:why "it broke"}})))
      (testing "the words of the core before it, under the same pid"
        (is (= silent (says new {:pid 1 :mark "old" :state :running :making? false})))
        (is (= silent (says new {:pid 1 :mark "old" :state :failed :failure {:why "it broke"}}))))
      (testing "a missing mark is nobody's own"
        (is (= silent (says new {:pid 1 :state :running :making? false})))
        (is (= silent (says (dissoc new :mark) {:pid 1 :state :running :making? false}))))
      (is (= silent (says new nil)))
      (finally (fs/delete-tree home)))))
