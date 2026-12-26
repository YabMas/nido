(ns nido.coordinator.source.start-failures-test
  "Which kept failures are owed a recovery, and when a cause may be recovered —
   decided without a coordinator, over failures and recoveries given as data."
  (:require
   [babashka.fs :as fs]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]
   [nido.coordinator.record.records :as records]
   [nido.coordinator.record.state :as cstate]
   [nido.coordinator.source.start-failures :as sf]
   [nido.core.client :as client]
   [nido.core.domain :as d]
   [nido.platform.core :as core]
   [nido.session.failure :as failure]
   [nido.test.runs :as test-runs]))


(defn- kept [id & {:keys [session message origin project]
                   :or   {session "feat" message "Timed out waiting for .nrepl-port"
                          origin {:kind :person} project "brian"}}]
  {:id id :at "2026-09-17T08:00:00Z" :project project :session session
   :instance-id (str project "--" session) :origin origin
   :error [{:class "clojure.lang.ExceptionInfo" :message message}]})

(defn- recovery [cause & {:keys [closed named settled runs]}]
  {:ws-id (str "ws-" cause) :cause cause :closed closed
   :named (set named) :settled (set settled)
   :runs (vec runs)})

(defn- run [state ended-at]
  {:state state :state-history [{:at "2026-09-17T00:00:00Z" :state :queued}
                                {:at ended-at :state state}]})

(def ^:private pacing {:poll-ms 60000 :ceiling-ms (* 8 60000)})

(defn- at [iso] (java.time.Instant/parse iso))

;; ── owed ─────────────────────────────────────────────────────────────────────

(deftest a-failure-is-owed-until-a-recovery-settled-it
  (let [a (kept "F1") b (kept "F2") c (kept "F3")
        cause (failure/cause a)]
    (is (= ["F2" "F3"]
           (mapv :id (sf/owed [a b c] [(recovery cause :closed {:at "t" :outcome :done}
                                                 :named ["F1" "F2"] :settled ["F1"])])))
        "only what a recovery settled is settled")
    (is (= ["F1" "F2" "F3"]
           (mapv :id (sf/owed [a b c] [(recovery cause :named ["F1" "F2"])])))
        "naming a failure settles nothing: a recovery that dies leaves its failures owed")))

(deftest a-recoverys-own-failed-start-is-never-owed
  (let [own (kept "F9" :origin {:kind :run :run-id "R" :source-type :session-failure})]
    (is (empty? (sf/owed [own] []))
        "a recovery whose own session cannot start is nothing another recovery could fix")))

;; ── in flight ────────────────────────────────────────────────────────────────

(deftest a-cause-is-held-while-any-recovery-of-it-is-in-flight
  (testing "a recovery run starting or running"
    (doseq [state [:queued :running]]
      (is (sf/in-flight? [(recovery "c" :runs [(run state "t")])] "c"))))
  (testing "a run that ended holds nothing, parked for a person or not — it paces instead"
    (is (not (sf/in-flight? [(recovery "c" :runs [(run :awaiting-review "t")])] "c")))
    (is (not (sf/in-flight? [(recovery "c" :runs [(run :failed "t") (run :done "t")])] "c"))))
  (testing "other causes hold nothing"
    (is (not (sf/in-flight? [(recovery "other" :runs [(run :running "t")])] "c")))))

;; ── pacing ───────────────────────────────────────────────────────────────────

(deftest a-cause-waits-longer-after-each-failed-recovery
  (let [ended "2026-09-17T10:00:00Z"]
    (is (sf/due? [] (at ended) pacing) "never tried: due")
    (is (sf/due? [(run :failed ended) (run :done ended)] (at ended) pacing)
        "the latest recovery did not fail: due")
    (testing "one failure waits one poll interval"
      (is (not (sf/due? [(run :failed ended)] (at "2026-09-17T10:00:59Z") pacing)))
      (is (sf/due? [(run :failed ended)] (at "2026-09-17T10:01:00Z") pacing)))
    (testing "three in a row wait four intervals"
      (let [runs [(run :failed ended) (run :failed ended) (run :failed ended)]]
        (is (not (sf/due? runs (at "2026-09-17T10:03:59Z") pacing)))
        (is (sf/due? runs (at "2026-09-17T10:04:00Z") pacing))))
    (testing "the delay never exceeds the ceiling, however many failed"
      (let [runs (vec (repeat 30 (run :failed ended)))]
        (is (sf/due? runs (at "2026-09-17T10:08:00Z") pacing)
            "a cause no recovery repairs costs one agent per ceiling, and is never given up on")))))

(deftest a-failed-recovery-does-not-stop-the-cause-being-recovered
  (is (sf/due? (vec (repeat 5 (run :failed "2026-09-17T00:00:00Z")))
               (at "2026-09-18T00:00:00Z") pacing)))

;; ── events ───────────────────────────────────────────────────────────────────

(deftest one-event-per-cause-naming-every-owed-failure
  (let [a1 (kept "F1" :session "feat-a" :message "Timed out waiting for .nrepl-port on 6101")
        a2 (kept "F3" :session "feat-b" :message "Timed out waiting for .nrepl-port on 6102")
        b1 (kept "F2" :message "jj workspace add failed")
        events (sf/recovery-events [a1 a2 b1] [] (at "2026-09-17T10:00:00Z") pacing)
        by-cause (group-by :cause events)]
    (is (= 2 (count events)) "two causes, two recoveries — not three")
    (let [e (first (get by-cause (failure/cause a1)))]
      (is (= "F1,F3" (:failures e)))
      (is (= "brian/feat-a,brian/feat-b" (:sessions e))
          "r3-sessions I1: the sessions it acts on, which the core grants its turn's Jobs")
      (is (= (str (failure/cause a1) "@F1") (:id e))
          "the ref is keyed by the cause and its earliest owed failure")
      (is (= :session-recovery (:adapter e)))
      (is (str/starts-with? (:title e) "recover brian/feat-a: ")))))

(deftest no-event-for-a-held-or-waiting-cause
  (let [f     (kept "F1")
        cause (failure/cause f)
        now   (at "2026-09-17T10:00:30Z")]
    (is (empty? (sf/recovery-events [f] [(recovery cause :runs [(run :running "t")])] now pacing))
        "held: a recovery of the cause is in flight, whatever ref it carries")
    (is (empty? (sf/recovery-events [f] [(recovery cause :runs [(run :failed "2026-09-17T10:00:00Z")])]
                                    now pacing))
        "waiting: its last recovery failed less than a poll interval ago")
    (is (= 1 (count (sf/recovery-events
                     [f] [(recovery cause :runs [(run :failed "2026-09-17T10:00:00Z")
                                                 (run :done "2026-09-17T10:00:00Z")])]
                     now pacing)))
        "a recovery that settled the cause ends the streak before it")))

(deftest durations-read-as-milliseconds
  (is (= 120000 (sf/duration-ms "2m")))
  (is (= 86400000 (sf/duration-ms "1d")))
  (is (nil? (sf/duration-ms "soon"))))

(deftest settled-failures-are-never-opened
  (let [opened (atom [])]
    (with-redefs [sf/kept-index   (constantly (mapv (fn [id] {:kind :start-failure :id id}) ["F1" "F2" "F3"]))
                  failure/failure (fn [id] (swap! opened conj id) (kept id))]
      (is (= ["F3"] (mapv :id (sf/undischarged-failures
                               [(recovery "c" :closed {:at "t"} :named ["F1" "F2"] :settled ["F1" "F2"])]))))
      (is (= ["F3"] @opened)
          "the records a recovery settled are known settled from their ids"))))

;; ── recovery runs ────────────────────────────────────────────────────────────

(defn- run-recovery [cause state & {:keys [named settled ended] :or {ended "2026-09-17T10:00:00Z"}}]
  (assoc (recovery cause :closed (when-not (#{:queued :running} state) {:at ended :outcome :dropped})
                   :named named :settled settled :runs [(run state ended)])
         :run? true))

(deftest a-run-settles-what-it-recorded-and-nothing-else
  (let [[a b] [(kept "F1") (kept "F2")]
        cause (failure/cause a)]
    (is (= ["F2"] (mapv :id (sf/owed [a b] [(run-recovery cause :done :named ["F1" "F2"] :settled ["F1"])])))
        "over, the run discharges only what it recorded restored or withdrawn")
    (is (= ["F1" "F2"] (mapv :id (sf/owed [a b] [(run-recovery cause :failed :named ["F1" "F2"])])))
        "a run that died settles nothing, though it is over")))

(deftest a-run-that-ended-leaving-its-cause-owed-paces-it
  (let [f     (kept "F1")
        cause (failure/cause f)
        now   (at "2026-09-17T10:00:30Z")]
    (doseq [state [:failed :awaiting-review]]
      (is (empty? (sf/recovery-events [f] [(run-recovery cause state :named ["F1"])] now pacing))
          (str "a run ended " (name state) " less than a poll interval ago holds the cause")))
    (is (empty? (sf/recovery-events [f] [(run-recovery cause :running :named ["F1"])] now pacing))
        "a running one holds it in flight")
    (is (= [(str cause "@F1#1")]
           (map :id (sf/recovery-events [f] [(run-recovery cause :failed :named ["F1"])]
                                        (at "2026-09-17T10:01:00Z") pacing)))
        "its retry is a new run: the id counts the runs the cause has had")))

(deftest recoveries-reads-the-recovery-runs-in-the-core
  (let [tmp (fs/create-temp-dir)]
    (try
      (with-redefs [core/nido-root (constantly (str tmp))]
        (cstate/ensure-dirs!)
        (let [cause (str "cause-" (random-uuid))
              start (fn [failures]
                      (let [id (test-runs/run! :nido :session-recovery
                                               {:adapter :session-recovery :id (str cause "@F1")
                                                :cause cause :failures failures} :running)]
                        [id (client/unit-of-work-key :nido id)]))
              end!  (fn [id] (client/command! (client/unit-of-work-key :nido id) (str "end/" id)
                                              {:command :record-outcome :job (str id " first")
                                               :outcome :completed}))
              [done done-k]   (start "F1,F2")
              [parked park-k] (start "F3")]
          (records/append-to-run! done-k {:kind :session-restored
                                          :outcomes [{:failure "F1" :outcome :restored}
                                                     {:failure "F2" :outcome :withdrawn}]})
          (records/append-to-run! park-k {:kind :blocker :summary "s" :needs "may I reset the cluster?"
                                          :after "a"})
          (end! done) (end! parked)
          (let [by (into {} (map (juxt :ws-id identity)) (filter #(= cause (:cause %)) (sf/recoveries)))]
            (is (= [:done :done #{"F1" "F2"}]
                   ((juxt (comp :outcome :closed) (comp :state first :runs) :settled) (by done))))
            (is (= :awaiting-review (-> (by parked) :runs first :state))
                "a run that recorded a blocker and settled nothing stopped for a person")
            (is (= 1 (count (get-in (by parked) [:entries :blocker])))))))
      (finally (fs/delete-tree tmp)))))

(deftest a-recovery-from-before-runs-settles-what-it-named-once-it-closed
  (let [tmp (fs/create-temp-dir)]
    (try
      (with-redefs [core/nido-root (constantly (str tmp))]
        (cstate/ensure-dirs!)
        (let [from (fn [ws n ref] {:holder ws :seq n :ref ref})
              ref  (fn [id] {:adapter :session-recovery :id id :title "recover"})]
          (records/archive!
           :nido
           [{:kind :session-restored :at "2026-09-01T10:00:00Z"
             :outcomes [{:failure "F2" :outcome :not-restored}]
             :from (from "ws-a" 1 (ref "c@F1"))}
            {:kind :closed :outcome :dismissed :at "2026-09-01T11:00:00Z" :by :person
             :from (from "ws-a" 2 (ref "c@F1"))}
            {:kind :session-restored :at "2026-09-02T10:00:00Z"
             :outcomes [{:failure "F4" :outcome :restored} {:failure "F5" :outcome :not-restored}]
             :from (from "ws-b" 1 (ref "d@F4"))}
            {:kind :closed :outcome :done :at "2026-09-02T11:00:00Z" :by :person
             :from (from "ws-b" 2 (ref "d@F4"))}
            {:kind :reopened :at "2026-09-02T12:00:00Z" :by :person
             :from (from "ws-b" 3 (ref "d@F4"))}])
          (let [by (into {} (map (juxt :ws-id identity)) (sf/recoveries))]
            (is (= [#{"F1" "F2"} {:at "2026-09-01T11:00:00Z" :outcome :dismissed} :done]
                   ((juxt :settled :closed (comp :state first :runs)) (by "ws-a")))
                "closed, it settled every failure its fire and its restores named, as it closed")
            (is (= #{"F4"} (:settled (by "ws-b")))
                "reopened since, it settles only what it restored")
            (is (= "c" (:cause (by "ws-a"))) "its cause read off its fire's id"))))
      (finally (fs/delete-tree tmp)))))

;; ── held per release, and kept settled ───────────────────────────────────────

(deftest a-cause-phoned-home-is-held-until-the-release-moves
  (let [a (kept "F1") b (kept "F2")
        cause (failure/cause a)
        phoned (assoc (recovery cause :closed {:at "2026-09-17T09:00:00Z" :outcome :done}
                                :named ["F1" "F2"] :runs [(run :done "2026-09-17T09:00:00Z")])
                      :entries {:session-diagnosis [{:verdict :nido-defect :failures ["F1" "F2"]}]
                                :session-phoned-home [{:failures ["F1" "F2"] :release "r1"
                                                       :defect {:id "m1" :body "b"}}]})
        now (at "2026-09-18T10:00:00Z")]
    (is (empty? (sf/recovery-events [a b] [phoned] now (assoc pacing :release "r1")))
        "every owed failure was phoned home under the release running now")
    (is (= 1 (count (sf/recovery-events [a b] [phoned] now (assoc pacing :release "r2"))))
        "a new release fires it again")
    (is (= 1 (count (sf/recovery-events [a b (kept "F3")] [phoned] now (assoc pacing :release "r1"))))
        "a failure not phoned home keeps the cause owed")))

(deftest a-hold-is-kept-by-the-source-a-release-was-built-from
  ;; A release is named <stamp>-<commit>: the same commit installed again, by an upgrade or in the
  ;; clutch a split made, is the same code and keeps the hold; only another commit lifts it.
  (let [a (kept "F1")
        cause (failure/cause a)
        phoned (assoc (recovery cause :closed {:at "2026-09-17T09:00:00Z" :outcome :done}
                                :named ["F1"] :runs [(run :done "2026-09-17T09:00:00Z")])
                      :entries {:session-diagnosis [{:verdict :nido-defect :failures ["F1"]}]
                                :session-phoned-home [{:failures ["F1"] :release "20260917-090000-abc123def456"
                                                       :defect {:id "m1" :body "b"}}]})
        now (at "2026-09-18T10:00:00Z")]
    (is (= "abc123def456" (sf/release-source "20260917-090000-abc123def456")))
    (is (= "r1" (sf/release-source "r1")) "a name with no commit is its own source")
    (is (empty? (sf/recovery-events [a] [phoned] now (assoc pacing :release "20260918-100000-abc123def456")))
        "a reinstall of the same commit keeps it held")
    (is (= #{"F1"} (sf/held [phoned] ["F1"] "20260918-100000-abc123def456")))
    (is (= 1 (count (sf/recovery-events [a] [phoned] now (assoc pacing :release "20260918-100000-fff000fff000"))))
        "a release built from other code fires it again")))

(deftest a-nido-defect-diagnosis-alone-does-not-hold-a-cause
  (let [a (kept "F1")
        cause (failure/cause a)
        diagnosed (assoc (recovery cause :closed {:at "2026-09-17T09:00:00Z" :outcome :done}
                                   :named ["F1"] :runs [(run :done "2026-09-17T09:00:00Z")])
                         :entries {:session-diagnosis [{:verdict :nido-defect :release "r1"
                                                         :failures ["F1"]}]})
        now (at "2026-09-18T10:00:00Z")]
    (is (= 1 (count (sf/recovery-events [a] [diagnosed] now (assoc pacing :release "r1"))))
        "a recovery that diagnosed and never recorded the hand-off phoned nothing home")))

(defn- with-core
  "Call `f` with a core, the kept failures and the home under a temp dir, the clutch holding brian."
  [f]
  (let [tmp (fs/create-temp-dir)]
    (try
      (with-redefs [core/nido-root       (constantly (str tmp))
                    core/nido-home       (constantly (str tmp))
                    failure/failures-dir (constantly (str (fs/path tmp "failures")))
                    sf/clutch-projects   (constantly [:brian])]
        (cstate/ensure-dirs!)
        (f tmp))
      (finally (fs/delete-tree tmp)))))

(defn- keep-failure!
  "Keep a failed start of brian's session `session` as the session band does, and answer its id."
  [session]
  (binding [*err* (java.io.StringWriter.)]
    (:id (failure/record! {:verb :up :session session :project "brian" :instance-id (str "brian--" session)
                           :opts {:project "brian"} :origin {:kind :person}}
                          (ex-info "Timed out waiting for .nrepl-port" {})))))

(defn- kept-files [tmp]
  (sort (map (comp str fs/file-name) (fs/glob (fs/path tmp "state") "recovery-kept-*"))))

(deftest a-failure-kept-settled-reads-settled
  (with-core
    (fn [tmp]
      (let [[f1 f2 f3 f4] (mapv keep-failure! ["a" "b" "c" "d"])]
        (sf/observe!)
        (sf/keep-settled! #{f1 f2})
        (sf/keep-settled! #{f3})
        (is (= #{} (sf/discharged-ids (sf/recoveries))) "what a split hands over reads nothing until it is recorded")
        (is (= 1 (sf/record-kept!)) "one project's journal takes it")
        (let [recs (sf/recoveries-in-core)]
          (is (= #{f1 f2 f3} (sf/discharged-ids recs)))
          (is (= [f4] (mapv :id (sf/owed-index recs)))))
        (is (= ["recovery-kept-settled.edn.recorded"] (map #(subs % 0 (count "recovery-kept-settled.edn.recorded")) (kept-files tmp)))
            "the file it was handed is set aside")
        (is (nil? (sf/record-kept!)) "and nothing is recorded twice")
        (testing "a pass cut short between the record and the rename records nothing twice"
          (sf/keep-settled! #{f1 f2 f3})
          (sf/record-kept!))
        (is (= 1 (count (filter #(= :recovery-kept (:kind %)) (records/journal-records :brian sf/journal-name)))))))))

(deftest a-failure-kept-held-stays-held-under-its-release
  (with-core
    (fn [_]
      (let [[f1 f9] (mapv keep-failure! ["a" "b"])]
        (sf/observe!)
        (sf/keep-held! [{:failures [f1 "of-another-clutch"] :release "r1" :defect {:id "d1" :body "b"}}])
        (sf/keep-settled! #{f9})
        (sf/record-kept!)
        (let [recs (sf/recoveries-in-core)]
          (is (= #{f1} (sf/held recs [f1 "F2"] "r1")) "held under the release it was phoned home under")
          (is (= #{} (sf/held recs [f1] "r2")) "…and no other")
          (is (= #{f9} (sf/discharged-ids recs)) "a hold settles nothing")
          (is (= [f1] (mapv :id (sf/owed-index recs))))
          (is (= [{:failures [f1] :release "r1" :defect {:id "d1" :body "b"}}]
                 (mapcat :held (filter #(= :recovery-kept (:kind %)) (records/journal-records :brian sf/journal-name))))
              "narrowed to the failures of the project whose journal holds it"))))))

(deftest the-running-release-is-what-the-core-recorded-at-its-start
  (with-core
    (fn [_]
      (is (nil? (sf/running-release)) "none before a core recorded one")
      (client/command! d/release-stream "release/r1"
                       {:command :record-running-release :release "20261215-120000-abc"})
      (is (= "20261215-120000-abc" (sf/running-release))))))

(deftest a-failure-is-held-under-every-release-a-record-names-it-under
  ;; a hold a split kept under r1, and a later recovery's under r2: neither hides the other
  (let [rec (fn [release] {:entries {:session-phoned-home [{:failures ["F1"] :release release}]}})
        recs [(rec "r2") (rec "r1")]]
    (is (= #{"F1"} (sf/held recs ["F1"] "r2")))
    (is (= #{"F1"} (sf/held recs ["F1"] "r1")))
    (is (sf/held? recs ["F1"] "r2"))
    (is (= #{} (sf/held recs ["F1"] "r3")))))

(deftest the-source-emits-nothing-while-what-is-settled-or-held-cannot-be-told
  (with-core
    (fn [_]
      (let [f1 (keep-failure! "a")
            emitted (atom [])
            poll! #(sf/poll-once! {:type :session-failure} (fn [e] (swap! emitted conj e)))]
        (sf/observe!)
        (sf/keep-settled! #{f1})
        (is (= :kept-import (:waiting-on (poll!))) "a split's hand-off not yet recorded settles nothing yet")
        (sf/record-kept!)
        (is (= :running-release (:waiting-on (poll!))) "no hold can be told under no recorded release")
        (client/command! d/release-stream "release/r1" {:command :record-running-release :release "r1"})
        (let [st (poll!)]
          (is (nil? (:waiting-on st)))
          (is (zero? (:owed st)) "the failure the split kept settled is owed nothing"))
        (is (empty? @emitted))))))
