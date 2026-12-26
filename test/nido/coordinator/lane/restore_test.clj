(ns nido.coordinator.lane.restore-test
  "What a restore brings back, and what it records on its recovery run."
  (:require
   [babashka.fs :as fs]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]
   [nido.coordinator.lane.restore :as restore]
   [nido.coordinator.record.records :as records]
   [nido.core.replica :as replica]
   [nido.coordinator.record.session-events :as session-events]
   [nido.coordinator.record.state :as cstate]
   [nido.coordinator.record.triggers :as triggers]
   [nido.coordinator.source.queue :as queue]
   [nido.coordinator.source.start-failures :as start-failures]
   [nido.core.client :as client]
   [nido.platform.core :as core]
   [nido.platform.phonehome :as phonehome]
   [nido.session.failure :as failure]
   [nido.session.lifecycle :as lifecycle]
   [nido.session.state :as sstate]
   [nido.test.runs :as test-runs]))

(defn- with-tmp
  "Call `f` with the ledger, the runs and the kept failures under a temp dir, the
   recovery trigger declared, and envelopes captured instead of queued."
  [f]
  (let [tmp      (fs/create-temp-dir)
        enqueued (atom [])]
    (try
      (with-redefs [core/nido-root          (constantly (str tmp))
                    sstate/sessions-root    (constantly (str (fs/path tmp "sessions")))
                    failure/failures-dir    (constantly (str (fs/path tmp "failures")))
                    queue/enqueue!          (fn [env] (swap! enqueued conj env) "queued")
                    triggers/load-for-project
                    (fn [p] (when (= :nido p)
                              [{:name :session-recovery :source {:type :session-failure}
                                :skill :recover-session :payload "x" :limits {:budget "1h"}}]))]
        (cstate/ensure-dirs!)
        (f enqueued))
      (finally (fs/delete-tree tmp)))))

(defn- typed!
  "A person typed a prompt in brian's session `n`, in its home, now."
  [n]
  (let [home (str (fs/path (sstate/sessions-root) "brian" n))]
    (fs/create-dirs home)
    (spit (str (fs/path home "CLAUDE.md")) "briefing")
    (session-events/append! (str "conv-" n) {:event :prompt :cwd home :prompt "bring it up"})))

(defn- keep-failure!
  "Keep a failed start as the session band does, and record it in the core as the intake host
   would on its next pass (`start-failures/observe!`)."
  [attempt message]
  (binding [*err* (java.io.StringWriter.)]
    (let [f (failure/record! (merge {:verb :up :session "feat" :project "brian"
                                     :instance-id "brian--feat" :opts {:project "brian"}
                                     :origin {:kind :person}}
                                    attempt)
                             (ex-info message {}))]
      (start-failures/observe!)
      f)))

(defn- recovery-run!
  "A recovery run for `f`'s cause, running, as the source's fire would start it; diagnosed unless
   told otherwise. Answers its core key."
  [f & {:keys [diagnosed? cause] :or {diagnosed? true}}]
  (let [cause (or cause (failure/cause f))
        id    (test-runs/run! :nido :session-recovery
                              {:adapter :session-recovery :id (str cause "@" (:id f))
                               :cause cause :failures (:id f)}
                              :running)
        k     (client/unit-of-work-key :nido id)]
    (when diagnosed?
      (records/append-to-run! k {:kind :session-diagnosis :failures [(:id f)] :verdict :one-off
                                 :cause "a stale pid" :evidence ["repl.log: pid 7 not running"]
                                 :remedy "cleared the pid file"}))
    k))

(defn- restored-on [k]
  (some #(when (= :session-restored (:kind %)) %) (records/of k)))

(deftest a-restore-refuses-an-undiagnosed-failure
  (with-tmp
    (fn [_]
      (let [f (keep-failure! {} "Timed out waiting for .nrepl-port")
            w (recovery-run! f :diagnosed? false)]
        (is (= :undiagnosed
               (try (restore/restore! :nido w) nil
                    (catch clojure.lang.ExceptionInfo e (:reason (ex-data e))))))))))

(deftest a-persons-session-comes-back-and-the-run-records-it
  (with-tmp
    (fn [enqueued]
      (typed! "feat")
      (let [f      (keep-failure! {} "Timed out waiting for .nrepl-port")
            w      (recovery-run! f)
            ups    (atom [])]
        (with-redefs [lifecycle/up! (fn [name opts] (swap! ups conj [name opts]) :up)]
          (let [{:keys [outcomes settled?]} (restore/restore! :nido w)]
            (is (= [{:failure (:id f) :outcome :restored :continuation {:kind :none}}] outcomes))
            (is settled? "nothing of the cause is owed any more")))
        (is (= "feat" (ffirst @ups)))
        (is (= {:kind :person :restoring (:id f)} (:origin (second (first @ups))))
            "a restore's own start says what it is restoring, so its failure is traceable")
        (is (empty? @enqueued) "a person's start continues nothing")
        (is (= :restored (-> (restored-on w) :outcomes first :outcome))
            "what became of it is recorded on the run")))))

(deftest a-start-nobody-typed-into-is-withdrawn-not-restored
  ;; 2026-11-04: a shared-PG outage failed the starts conductors' agents had made — kept with a
  ;; person's origin — and the recovery brought all nine back up, on workstreams nobody was in.
  (with-tmp
    (fn [enqueued]
      (typed! "other")
      (let [f   (keep-failure! {} "reading shared flyway history failed: FATAL: the database system is shutting down")
            w   (recovery-run! f)
            ups (atom 0)]
        (with-redefs [lifecycle/up! (fn [& _] (swap! ups inc))]
          (let [{:keys [outcomes settled?]} (restore/restore! :nido w)]
            (is (= [{:failure (:id f) :outcome :withdrawn :why :no-person}] outcomes)
                "a prompt in another session is no one at work in this one")
            (is settled? "nothing is left owed")))
        (is (zero? @ups) "nothing is brought up")
        (is (empty? @enqueued))))))

(deftest a-prompt-typed-in-the-millisecond-its-start-failed-is-a-persons
  (with-tmp
    (fn [_]
      (let [home (str (fs/path (sstate/sessions-root) "brian" "feat"))
            told #(restore/continuation % {:typed? (#'restore/typed-before? %)})
            f    {:session "feat" :project "brian" :origin {:kind :person}}]
        (fs/create-dirs home)
        (spit (str (fs/path home "CLAUDE.md")) "briefing")
        (session-events/append! "conv" {:event :prompt :cwd home :prompt "bring it up" :at "2026-01-01T00:00:00.058Z"})
        (is (= {:kind :none} (told (assoc f :at "2026-01-01T00:00:00.058296Z"))) "typed before it")
        (is (= {:kind :none} (told (assoc f :at "2026-01-01T00:00:00.058Z"))) "at the same moment")
        (is (= {:kind :withdrawn :why :no-person} (told (assoc f :at "2026-01-01T00:00:00.057999Z")))
            "a prompt typed after it says nothing of who was at work before")))))

(deftest a-start-whose-prompt-log-cannot-be-read-stays-owed
  ;; An unreadable log says nothing about who typed: withdrawing on it would close a person's
  ;; recovery on a disk error, and throwing would stop every other failure's restore.
  (with-tmp
    (fn [enqueued]
      (let [f   (keep-failure! {} "Timed out waiting for .nrepl-port")
            w   (recovery-run! f)
            ups (atom 0)]
        (with-redefs [lifecycle/up!                (fn [& _] (swap! ups inc))
                      session-events/prompts-since (fn [_] (throw (ex-info "disk gone" {})))]
          (let [{:keys [outcomes settled?]} (restore/restore! :nido w)]
            (is (= [:not-restored] (map :outcome outcomes)))
            (is (nil? (:why (first outcomes))) "not withdrawn as nobody's")
            (is (not settled?) "the failure stays owed")))
        (is (zero? @ups))
        (is (empty? @enqueued))))))

(deftest a-start-that-fails-again-is-not-restored-and-stays-owed
  (with-tmp
    (fn [_]
      (typed! "feat")
      (let [f (keep-failure! {} "Timed out waiting for .nrepl-port")
            w (recovery-run! f)]
        (with-redefs [lifecycle/up! (fn [& _] (throw (ex-info "Timed out waiting for .nrepl-port"
                                                              {:session-failure/id "F-again"})))]
          (let [{:keys [outcomes settled?]} (restore/restore! :nido w)]
            (is (= :not-restored (:outcome (first outcomes))))
            (is (= "F-again" (:failure-left (first outcomes)))
                "the outcome names the failure its own attempt kept")
            (is (not settled?) "a failure nobody brought back is still owed")))))))

(deftest a-restore-refuses-a-run-that-is-not-a-recovery
  (with-tmp
    (fn [_]
      (let [k (client/unit-of-work-key :nido (test-runs/run! :nido :review-analysis {:id "rr"} :running))]
        (is (= :not-a-recovery
               (try (restore/restore! :nido k) nil
                    (catch clojure.lang.ExceptionInfo e (:reason (ex-data e))))))))))

(deftest a-start-made-for-a-run-or-a-reply-is-withdrawn
  ;; The core runs every turn: a turn whose session did not come up ended failed there, and intake
  ;; drops an envelope that would continue it, so there is nothing a restore could hand on.
  (with-tmp
    (fn [enqueued]
      (doseq [origin [{:kind :run :run-id "R"} {:kind :resume :project :brian :ws-id "w" :input "x"}]]
        (is (= {:kind :withdrawn} (restore/continuation {:origin origin} {:typed? true}))))
      (let [f (keep-failure! {:origin {:kind :run :run-id "R"}} "Timed out waiting for .nrepl-port")
            w (recovery-run! f)]
        (with-redefs [lifecycle/up! (fn [& _] (throw (Exception. "must not start")))]
          (let [{:keys [outcomes settled?]} (restore/restore! :nido w)]
            (is (= [:withdrawn] (map :outcome outcomes)))
            (is settled?)
            (is (empty? @enqueued) "nothing is handed to the daemon")))))))

(deftest a-start-under-a-name-up-refuses-is-withdrawn-not-retried
  (with-tmp
    (fn [enqueued]
      (let [f   (keep-failure! {:session "teacher assistant contextual awerness"}
                               "Error: Failed to parse name pattern: Syntax error")
            w   (recovery-run! f)
            ups (atom 0)]
        (with-redefs [lifecycle/up! (fn [& _] (swap! ups inc))]
          (let [{:keys [outcomes settled?]} (restore/restore! :nido w)]
            (is (= [{:failure (:id f) :outcome :withdrawn}] outcomes))
            (is settled? "nothing is left owed")))
        (is (zero? @ups) "restoring it could only be refused again")
        (is (empty? @enqueued))))))

(deftest a-persons-session-comes-back-on-the-workstream-holding-it
  (with-tmp
    (fn [_]
      (typed! "feat")
      (let [f   (keep-failure! {} "Timed out waiting for .nrepl-port")
            w   (recovery-run! f)
            ups (atom [])]
        (with-redefs [lifecycle/up! (fn [name opts] (swap! ups conj [name opts]) :up)
                      nido.coordinator.record.workstream/of-session
                      (fn [p s] (when (= [:brian "feat"] [p s]) "ws-9"))]
          (restore/restore! :nido w))
        (is (= "ws-9" (:runtime-key (second (first @ups))))
            "a failure kept with no key comes back on its workstream's runtime, not one of its own")))))

;; ── dismissing a recovery that left its cause owed ──────────────────────────

(deftest a-person-dismisses-a-parked-recovery-and-what-it-named-is-settled
  (with-tmp
    (fn [_]
      (let [cause  (str "cause-" (random-uuid))
            start  (fn [failures status]
                     (test-runs/run! :nido :session-recovery
                                     {:adapter :session-recovery :id (str cause "@F1")
                                      :cause cause :failures failures} status))
            parked (start "F1,F2" :running)
            live   (start "F3" :running)
            by-id  (fn [] (into {} (map (juxt :ws-id identity)) (start-failures/recoveries)))
            reason (fn [f] (try (f) nil (catch clojure.lang.ExceptionInfo e (:reason (ex-data e)))))]
        (records/append-to-run! (client/unit-of-work-key :nido parked)
                                {:kind :blocker :summary "s" :needs "may I reset the cluster?" :after "a"})
        (client/command! (client/unit-of-work-key :nido parked) (str "end/" parked)
                         {:command :record-outcome :job (str parked " first") :outcome :completed})
        (is (= :awaiting-review (-> ((by-id) parked) :runs peek :state)) "parked, it stopped for a person")
        (is (= :in-flight (reason #(restore/dismiss! :nido live nil))) "a running recovery is not dismissed")
        (is (= :no-such-recovery (reason #(restore/dismiss! :nido "no-such-run" nil))))
        (is (= {:recovery parked :settles ["F1" "F2"]} (restore/dismiss! :nido parked "handled by hand")))
        (let [r ((by-id) parked)]
          (is (= #{"F1" "F2"} (:settled r)) "dismissed, it settles everything it named")
          (is (= :dismissed (-> r :closed :outcome)))
          (is (= (:at (peek (vec (records/of (records/journal :nido start-failures/journal-name)))))
                 (-> r :dismissed :at))
              "the dismissal is read with the time it was recorded")
          (is (= (-> r :dismissed :at) (-> r :closed :at))
              "and the recovery closed then, not when its run stopped")
          (is (= :done (-> r :runs peek :state)) "and no longer paces its cause"))
        (is (= :settled (reason #(restore/dismiss! :nido parked nil))) "a second dismissal records nothing")
        (is (= [{:kind :recovery-dismissed :recovery parked :by :person :note "handled by hand"}]
               (mapv #(select-keys % [:kind :recovery :by :note])
                     (records/of (records/journal :nido start-failures/journal-name)))))))))

;; phone-home! acts for the run the calling turn runs in; a test stands in for that turn.
(defn- phone-home-in! [unit-of-work-key body]
  (with-redefs [restore/recovery-run-key (constantly unit-of-work-key)]
    (restore/phone-home! body)))

(deftest a-process-running-in-no-turn-phones-nothing-home
  (with-tmp
    (fn [_]
      (let [sent (atom [])]
        (with-redefs [restore/recovery-run-key (constantly nil)
                      phonehome/send! (fn [m] (swap! sent conj m) m)]
          (is (= :no-run (try (restore/phone-home! "boom") nil
                              (catch clojure.lang.ExceptionInfo e (:reason (ex-data e))))))
          (is (empty? @sent)))))))

(deftest a-defect-is-recorded-on-its-run-before-it-is-sent-and-handed-off-again-from-that-record
  (with-tmp
    (fn [_]
      (let [f    (keep-failure! {} "Timed out waiting for .nrepl-port")
            w    (recovery-run! f :diagnosed? false)
            sent (atom [])]
        (with-redefs [start-failures/running-release (constantly "r1")
                      start-failures/clutch-projects (constantly [:nido :brian])
                      phonehome/send! (fn [m] (swap! sent conj m) (select-keys m [:id :kind]))]
          (is (= :not-a-nido-defect
                 (try (phone-home-in! w "boom") nil (catch clojure.lang.ExceptionInfo e (:reason (ex-data e)))))
              "an undiagnosed recovery phones nothing home")
          (records/append-to-run! w {:kind :session-diagnosis :failures [(:id f)] :verdict :nido-defect
                                     :cause "a race in up!" :evidence ["lifecycle.clj:1"]
                                     :remedy "phone it home"})
          (testing "nothing is sent unless the record is written"
            (with-redefs [records/append-to-run! (fn [& _] (throw (ex-info "core down" {})))]
              (is (thrown? Exception (phone-home-in! w "boom"))))
            (is (empty? @sent)))
          (let [{:keys [id]} (phone-home-in! w "boom")
                rec  (some #(when (= :session-phoned-home (:kind %)) %) (records/of w))
                body (-> rec :defect :body)]
            (is (= {:failures [(:id f)] :release "r1" :defect {:id id :body body}}
                   (select-keys rec [:failures :release :defect]))
                "the run records the failures, the release and the defect under the id it is sent with")
            (is (str/starts-with? body "boom"))
            (is (str/includes? body "r1") "the body names the release")
            (is (str/includes? body (:id f)) "and the failures held in the origin clutch")
            (is (every? #(str/includes? body %) [(str "Cause " (failure/cause f)) "release r1" (:id f)])
                "the body alone names the cause, the release and the failures held")
            (is (= [{:kind :defect :body body :id id}] @sent))
            (reset! sent [])
            (is (= [id] (restore/hand-off-phoned-home!))
                "the clutch hands it off again under its recorded id")
            (is (= [{:kind :defect :body body :id id}] @sent))
            (reset! sent [])
            (with-redefs [start-failures/running-release (constantly "r2")]
              (is (= [] (restore/hand-off-phoned-home!)) "a record under another release is not handed again"))))))))

(deftest phoning-one-defect-home-again-after-a-send-that-threw-is-one-message
  (with-tmp
    (fn [_]
      (let [f    (keep-failure! {} "Timed out waiting for .nrepl-port")
            w    (recovery-run! f :diagnosed? false)
            sent (atom [])]
        (records/append-to-run! w {:kind :session-diagnosis :failures [(:id f)] :verdict :nido-defect
                                   :cause "a race in up!" :evidence ["lifecycle.clj:1"]
                                   :remedy "phone it home"})
        (with-redefs [start-failures/running-release (constantly "r1")
                      start-failures/clutch-projects (constantly [:nido :brian])]
          (with-redefs [phonehome/send! (fn [_] (throw (ex-info "disk full" {})))]
            (is (thrown? Exception (phone-home-in! w "boom"))))
          (with-redefs [phonehome/send! (fn [m] (swap! sent conj m) (select-keys m [:id :kind]))]
            (phone-home-in! w "boom, again")
            (restore/hand-off-phoned-home!))
          (let [recs (filter #(= :session-phoned-home (:kind %)) (records/of w))]
            (is (= 1 (count recs)) "the retry writes no second record")
            (is (= #{(-> recs first :defect :id)} (set (map :id @sent)))
                "every hand-off, the retry's and intake's, is under the one id")
            (is (= #{(-> recs first :defect :body)} (set (map :body @sent))) "and carries what the record carries")
            (is (str/starts-with? (-> recs first :defect :body) "boom\n") "the body the first, failed send composed")))))))

(deftest a-restore-refuses-a-nido-defect-held-under-the-running-release
  (with-tmp
    (fn [_]
      (let [f (keep-failure! {} "Timed out waiting for .nrepl-port")
            w (recovery-run! f :diagnosed? false)
            ups (atom [])]
        (records/append-to-run! w {:kind :session-diagnosis :failures [(:id f)] :verdict :nido-defect
                                   :cause "a race in up!" :evidence ["lifecycle.clj:1"]
                                   :remedy "phone it home"})
        (with-redefs [start-failures/running-release (constantly "r1")
                      start-failures/clutch-projects (constantly [:nido :brian])
                      phonehome/send! (fn [m] (select-keys m [:id :kind]))
                      lifecycle/up! (fn [n _] (swap! ups conj n) :up)]
          (phone-home-in! w "boom")
          (is (= :held (try (restore/restore! :nido w) nil
                            (catch clojure.lang.ExceptionInfo e (:reason (ex-data e))))))
          (is (empty? @ups) "nothing it names is brought up")
          (with-redefs [start-failures/running-release (constantly "r2")]
            (is (= [(:id f)] (map :failure (:outcomes (restore/restore! :nido w))))
                "under another release it restores")))))))

(deftest a-new-failure-of-a-held-cause-leaves-the-held-one-failed
  (with-tmp
    (fn [_]
      (let [f1 (keep-failure! {} "Timed out waiting for .nrepl-port")
            w  (recovery-run! f1 :diagnosed? false)]
        (records/append-to-run! w {:kind :session-diagnosis :failures [(:id f1)] :verdict :nido-defect
                                   :cause "a race in up!" :evidence ["lifecycle.clj:1"]
                                   :remedy "phone it home"})
        (with-redefs [start-failures/running-release (constantly "r1")
                      start-failures/clutch-projects (constantly [:nido :brian])
                      phonehome/send! (fn [m] (select-keys m [:id :kind]))
                      lifecycle/up! (fn [_ _] :up)]
          (phone-home-in! w "boom")
          (let [f2 (keep-failure! {:session "feat2" :instance-id "brian--feat2"}
                                  "Timed out waiting for .nrepl-port")]
            (is (= (failure/cause f1) (failure/cause f2)) "one cause")
            (is (= [(:id f2)] (map :failure (:outcomes (restore/restore! :nido w))))
                "the new failure is restored, the held one is not")))))))

(defn- legacy-cause
  "The key a release before causes became the clutch's gave `f`'s cause."
  [f]
  (let [text (#'failure/cause-text f)]
    (str (:project f) "-" (subs (#'failure/sha1-hex (str (:project f) "|" text)) 0 12))))

(deftest a-recovery-fired-under-an-earlier-cause-key-restores-what-it-was-fired-for
  ;; Its payload keeps the <project>-<hash> key; the kept failure now reads as cause-<hash>.
  (with-tmp
    (fn [_]
      (typed! "feat")
      (let [f   (keep-failure! {} "Timed out waiting for .nrepl-port")
            old (legacy-cause f)
            w   (recovery-run! f :cause old)
            ups (atom [])]
        (is (not= old (failure/cause f)))
        (testing "the recovery reads under the cause its failures have now"
          (is (some #(= (failure/cause f) (:cause %)) (start-failures/recoveries))))
        (with-redefs [lifecycle/up! (fn [name opts] (swap! ups conj [name opts]) :up)]
          (let [{:keys [outcomes settled?]} (restore/restore! :nido w)]
            (is (= [(:id f)] (map :failure outcomes)) "the failure it was fired for is restored")
            (is settled?)))
        (is (= "feat" (ffirst @ups)))))))

(deftest phoning-a-defect-home-again-reuses-the-id-the-run-recorded
  ;; A record written under an id an earlier key derived is the one message: its id is reused.
  (with-tmp
    (fn [_]
      (let [f    (keep-failure! {} "Timed out waiting for .nrepl-port")
            w    (recovery-run! f :diagnosed? false)
            body (str "a race in up!\n\nCause " (failure/cause f) ", held in the origin clutch under release "
                      "20261101-000000-abc: " (:id f))
            sent (atom [])]
        (records/append-to-run! w {:kind :session-diagnosis :failures [(:id f)] :verdict :nido-defect
                                   :cause "a race in up!" :evidence ["lifecycle.clj:1"]
                                   :remedy "phone it home"})
        (records/append-to-run! w {:kind :session-phoned-home :failures [(:id f)] :release "20261101-000000-abc"
                                   :defect {:id "defect-recorded-earlier" :body body}})
        (with-redefs [start-failures/running-release (constantly "20261102-000000-abc")
                      start-failures/clutch-projects (constantly [:nido :brian])
                      phonehome/send! (fn [m] (swap! sent conj m) (select-keys m [:id :kind]))]
          (phone-home-in! w "boom"))
        (is (= [{:kind :defect :id "defect-recorded-earlier" :body body}] @sent)
            "the message recorded is the one sent, naming its cause, failures and release")
        (is (= 1 (count (filter #(= :session-phoned-home (:kind %)) (records/of w))))
            "no second record")))))

(deftest one-defect-from-two-clutches-is-two-messages
  ;; The person's answer: a nido defect reaches the mothership once for each clutch it fails in.
  (let [id (fn [clutch release]
             (with-redefs [phonehome/origin (constantly clutch)]
               (#'restore/defect-id "a race in up!" release)))]
    (is (= (id "brian" "20261201-093336-abc") (id "brian" "20261202-101010-abc"))
        "the same clutch and source: one message, however often the release is reinstalled")
    (is (not= (id "brian" "20261201-093336-abc") (id "mothership" "20261201-093336-abc"))
        "another clutch: a message of its own")))

(deftest a-kept-failure-is-recorded-in-the-core-once
  ;; The session band keeps a failed start in a file; the intake host records it in the core, so
  ;; the surfaces reading the core are told of it — once, whoever sees it first.
  (with-tmp
    (fn [_]
      (with-redefs [start-failures/clutch-projects (constantly [:brian])]
        (let [f (binding [*err* (java.io.StringWriter.)]
                  (failure/record! {:verb :up :session "feat" :project "brian" :instance-id "brian--feat"
                                    :opts {:project "brian"} :origin {:kind :unit :ws "brian/ws-1" :unit "u1"}}
                                   (ex-info "Timed out waiting for .nrepl-port" {})))]
          (is (empty? (start-failures/kept-index)) "kept, but not yet recorded")
          (is (= [(:id f)] (start-failures/observe!)))
          (is (= [] (start-failures/observe!)) "a second look records nothing")
          (reset! @#'start-failures/recorded #{})
          (is (= [] (start-failures/observe!)) "nor does another process that has seen none of it")
          (let [[r :as rs] (start-failures/kept-index)]
            (is (= 1 (count rs)))
            (is (= {:id (:id f) :project "brian" :session "feat" :verb :up
                    :origin {:kind :unit :ws "brian/ws-1" :unit "u1"}
                    :message "Timed out waiting for .nrepl-port"}
                   (select-keys r [:id :project :session :verb :origin :message])))
            (is (= (failure/cause f) (:cause r)) "under the cause it is recovered by")
            (is (= [(:id f)] (map :id (start-failures/owed-index (start-failures/recoveries))))
                "and owed, as the core holds it")))))))

(deftest a-reader-of-the-kept-failures-is-told-when-one-is-recorded-or-settled
  ;; The core's index replaces listing the kept files: a reading of it is in its trace, so a
  ;; failure recorded — and a recovery dismissed — moves it.
  (with-tmp
    (fn [_]
      (with-redefs [start-failures/clutch-projects (constantly [:brian])]
        (let [[_ reads] (replica/traced #(start-failures/kept-index))]
          (is (not (replica/moved? reads)))
          (keep-failure! {} "Timed out waiting for .nrepl-port")
          (is (replica/moved? reads) "a failure recorded moves it"))))))

(deftest a-failure-that-cannot-be-recorded-is-said-once-and-passed-over
  (with-tmp
    (fn [_]
      (with-redefs [start-failures/clutch-projects (constantly [:brian])]
        (let [err  (java.io.StringWriter.)
              mine (binding [*err* (java.io.StringWriter.)]
                     (failure/record! {:verb :up :session "s" :project "brian" :opts {}} (ex-info "x" {})))
              away (binding [*err* (java.io.StringWriter.)]
                     (failure/record! {:verb :up :session "s" :project "elsewhere" :opts {}} (ex-info "y" {})))]
          (with-redefs [records/decide-and-append! (fn [_ _] (throw (ex-info "journal record refused" {:refused :stale})))]
            (binding [*err* err]
              (is (= [] (start-failures/observe!)))
              (is (= [] (start-failures/observe!)))))
          (is (= 1 (count (re-seq #"could not record" (str err))))
              "a refusal for now is said once; another clutch's project's passed over in silence")
          (is (not (re-find (re-pattern (:id away)) (str err))))
          (is (empty? (start-failures/kept-index)))
          (is (= [(:id mine)] (start-failures/observe!))
              "and tried again: once the core takes it, it is recorded"))))))
