(ns nido.boot.retry-test
  "The retry rule beside the once-only intake: an opted-in reaction that failed is attempted
   again while its event stays admitted once; past the cap it is put to the person on its owner;
   a closed owner settles it; a newer identity for the item supersedes it."
  (:require
   [babashka.fs :as fs]
   [clojure.test :refer [deftest is testing]]
   [nido.boot.intake :as intake]
   [nido.coordinator.daemon.halt :as halt]
   [nido.coordinator.lane.pipeline :as pipeline]
   [nido.coordinator.lane.reaction-retry :as retry]
   [nido.coordinator.record.state :as cstate]
   [nido.coordinator.record.workstream :as ws]
   [nido.coordinator.source.registry :as sources]
   [nido.coordinator.work :as work]
   [nido.coordinator.work.core :as wcore]
   [nido.core.client :as core-client]
   [nido.core.domain :as d]
   [nido.platform.core :as core]
   [nido.platform.project :as project]
   [nido.test.fake-core :as fake-core]))

(defn- with-home [f]
  (let [tmp (fs/create-temp-dir)]
    (try
      (with-redefs [core/nido-root (constantly (str tmp))
                    project/list-projects (fn [] {"brian" {:directory (str tmp)}})]
        (cstate/ensure-dirs!)
        (sources/register-source! {:type :test-src :schema [:map] :events [:map]
                                   :start! (fn [_ _] {:stop! (fn [])})})
        (fake-core/with-fake-core f))
      (finally (fs/delete-tree tmp)))))

(def ^:private policy {:attempts 2 :backoff "1s" :ceiling "1s"})

(def ^:private watched
  {:name :watch :skill :fix :payload "{{event/id}}" :source {:type :test-src :view :bugs}
   :limits {:budget "1h"} :retry policy})

(defn- tbp [& triggers] {:brian (vec triggers)})

(defn- deliver! [event-id]
  (sources/emit-broadcast! {:type :test-src :source-config {:type :test-src :view :bugs :project :brian}
                            :event-id event-id :payload {:id "BR-9" :title "Crash"}}))

(defn- step!
  "Commit `commands` on core stream `k` as the daemon would, a unit's session first made ready."
  [c k unit commands]
  (swap! (:states c) update k
         (fn [s] (reduce (fn [s cmd]
                           (let [[s2 _ r] (d/step s cmd)]
                             (when r (throw (ex-info (str "refused: " (pr-str r)) {:command cmd})))
                             s2))
                         (assoc-in s [:units unit :session] {:status :ready :cwd "/w"})
                         commands))))

(defn- end-turn!
  "Run the reaction's awaited turn to `outcome`, starting it when the core has not."
  [c {:keys [kind ws-id unit run-id turn]} outcome]
  (let [k    (if (= :run kind) (core-client/unit-of-work-key :brian run-id) (wcore/ws-key :brian ws-id))
        u    (if (= :run kind) run-id unit)
        st   (get @(:states c) k)
        spec (or (get-in st [:jobs turn :spec]) {:executor :claude :instructions "go"})]
    (step! c k u (concat (when-not (get-in st [:jobs turn])
                           [{:command :start-job :job turn :unit u :spec spec}])
                         [{:command :record-outcome :job turn :outcome outcome}]))))

(defn- close-owner!
  "Close the workstream of target `target` in the core, stopping what runs on it."
  [c {:keys [ws-id unit]}]
  (step! c (wcore/ws-key :brian ws-id) unit [{:command :close-workstream :stop? true}]))

(defn- the-record [] (first (retry/records)))

(defn- make-due! []
  ;; The delay has elapsed: due now.
  (let [r (the-record)]
    (#'retry/update-record! (:project r) (:trigger r) (:identity r)
                            #(cond-> % (:due-at %) (assoc :due-at "2000-01-01T00:00:00Z")))))

(defn- turns-of [c k] (set (keys (:jobs (get @(:states c) k)))))

(deftest a-failed-reaction-is-attempted-again-while-its-event-stays-admitted-once
  (with-home
    (fn [c]
      (let [t (tbp watched)]
        (is (= :delivered (deliver! "page-1@E1")))
        (intake/dispatch-claims! t)
        (let [{:keys [target owner] :as r} (the-record)
              k (wcore/ws-key :brian (:ws-id target))]
          (is (= :pending (:state r)) "the opted-in fire's reaction is armed")
          (is (= (:ws-id target) owner) "a unit reaction's owner is its workstream, from arming")
          (intake/retry-pass! t)
          (is (true? (:awaiting? (the-record))) "underway — its session still coming up — it waits")
          (end-turn! c target :failed)
          (intake/retry-pass! t)
          (is (some? (:due-at (the-record))) "failed and idle, an attempt is scheduled")
          (intake/retry-pass! t)
          (is (= 0 (:attempts (the-record))) "not before its delay")
          (make-due!)
          (is (= :duplicate (deliver! "page-1@E1")) "a re-delivery is the queue's duplicate, and no retry")
          (intake/dispatch-claims! t)
          (intake/retry-pass! t)
          (is (= 1 (:attempts (the-record))))
          (is (some #(.startsWith ^String % (str (:unit target) " attempt 1 ")) (turns-of c k))
              "the attempt is a new turn on the reaction's own unit")
          (testing "the attempt is keyed by its target, the identity and its ordinal"
            (is (some #(= "fire/brian/watch/event/page-1@E1/attempt/1" (:key %)) @(:sent c)))))))))

(deftest an-attempt-is-not-made-while-the-trigger-breaker-is-open-or-the-reaction-is-settled
  (with-home
    (fn [c]
      (let [t (tbp watched)]
        (deliver! "page-1@E1")
        (intake/dispatch-claims! t)
        (end-turn! c (:target (the-record)) :failed)
        (intake/retry-pass! t)
        (make-due!)
        (with-redefs [nido.coordinator.daemon.breakers/tripped? (constantly true)]
          (intake/retry-pass! t))
        (is (= 0 (:attempts (the-record))) "held back by the breaker, it waits uncounted")
        (retry/register-settled! :fix (fn [_ _ _] true))
        (try (intake/retry-pass! t)
             (is (= :settled (:state (the-record))) "settled meanwhile, it is not attempted")
             (finally (retry/register-settled! :fix nil)))))))

;; [a-halt-stops-the-retries-under-way]: the pass reads the halt as clear, and it is recorded before
;; the attempt is made.
(deftest an-attempt-a-halt-stops-stays-due-and-is-made-after-resume
  (with-home
    (fn [c]
      (let [t (tbp watched)]
        (deliver! "page-1@E1")
        (intake/dispatch-claims! t)
        (let [{:keys [target]} (the-record)
              k (wcore/ws-key :brian (:ws-id target))]
          (end-turn! c target :failed)
          (intake/retry-pass! t)
          (make-due!)
          (let [due (the-record) turns (turns-of c k)
                read-reaction work/reaction-reading]
            (with-redefs [work/reaction-reading (fn [& args]
                                                  (let [r (apply read-reaction args)] (halt/halt! {:source :user}) r))]
              (is (= "" (with-out-str (binding [*err* *out*] (intake/retry-pass! t)))) "and no failure is said"))
            (intake/retry-pass! t)
            (is (= due (the-record)) "due as it was, counted neither as made nor as refused")
            (is (= turns (turns-of c k)))
            (halt/resume!)
            (intake/retry-pass! t)
            (is (= 1 (:attempts (the-record))))
            (is (= (inc (count turns)) (count (turns-of c k))))))))))

;; A trigger turned to a dry run after its reaction failed: its fire is only ever said, so no
;; attempt starts a turn — the due attempt waits uncounted, and so does a newer change's takeover.
(deftest an-attempt-is-not-made-while-its-trigger-is-a-dry-run
  (with-home
    (fn [c]
      (let [t (tbp watched)
            dry (tbp (assoc watched :dry-run? true))]
        (deliver! "page-1@E1")
        (intake/dispatch-claims! t)
        (let [{:keys [target]} (the-record)
              k (wcore/ws-key :brian (:ws-id target))]
          (end-turn! c target :failed)
          (intake/retry-pass! t)
          (make-due!)
          (let [turns (turns-of c k)]
            (intake/retry-pass! dry)
            (is (= 0 (:attempts (the-record))) "a dry run's due attempt waits uncounted")
            (is (= turns (turns-of c k)) "and no turn is started")
            (sources/emit-broadcast! {:type :test-src :source-config {:type :test-src :view :bugs :project :brian}
                                      :event-id "page-1@E2" :payload {:id "BR-9" :title "Crash"}})
            (is (re-find #"dry run — brian/watch would fire .*page-1@E2"
                         (with-out-str (intake/dispatch-claims! dry)))
                "the newer change is said as a fire the trigger would make")
            (intake/retry-pass! dry)
            (is (= :superseded (:state (retry/record "brian" "watch" "page-1@E1"))))
            (is (= 0 (:ordinal (retry/record "brian" "watch" "page-1@E2")))
                "the newer change's takeover is not attempted under a dry run either")
            (is (= turns (turns-of c k)) "still no turn started")
            (intake/retry-pass! t)
            (is (= 1 (:ordinal (retry/record "brian" "watch" "page-1@E2")))
                "and it runs once the trigger is no dry run")))))))

(defn- fail-through-cap! [c t]
  (end-turn! c (:target (the-record)) :failed)
  (intake/retry-pass! t)
  (dotimes [_ 2]
    (make-due!)
    (intake/retry-pass! t)
    (end-turn! c (:target (the-record)) :failed)
    (intake/retry-pass! t)))

(deftest an-exhausted-unit-reaction-is-put-to-the-person-on-its-owner
  (with-home
    (fn [c]
      (let [t (tbp watched)]
        (deliver! "page-1@E1")
        (intake/dispatch-claims! t)
        (fail-through-cap! c t)
        (let [r (the-record) owner (:owner r)]
          (is (= :exhausted (:state r)))
          (is (= 2 (:attempts r)))
          (let [b (last (ws/entries-of :brian owner :blocker))]
            (is (= (:seq b) (last (:blockers r))) "the record keeps the blocker's seq")
            (is (= ["Try again" "Let it be"] (mapv :label (:options b)))))
          (is (= (last (:blockers r)) (pipeline/owed-blocker :brian owner))
              "an unanswered blocker places the owner at :blocked")
          (testing "Let it be drops it"
            (ws/append-entry! :brian owner {:kind :blocker-answered}
                              (pr-str {:format :blocker-answered :blocker-seq (last (:blockers r))
                                       :letter "B" :label "Let it be" :summary "Stop retrying."}))
            (intake/retry-pass! t)
            (is (= :dropped (:state (the-record))))))))))

(def ^:private watched-run (assoc watched :name :groom :run? true))

(deftest an-exhausted-run-reaction-is-asked-on-the-workstream-made-for-it-at-the-cap
  (with-home
    (fn [c]
      (let [t (tbp watched-run)]
        (deliver! "page-1@E1")
        (intake/dispatch-claims! t)
        (is (nil? (:owner (the-record))) "a run reaction has no owner while its ref names none")
        (end-turn! c (:target (the-record)) :failed)
        (intake/retry-pass! t)
        (is (nil? (ws/find-by-ref :brian :notion "BR-9")) "no workstream made before the cap")
        (dotimes [_ 2]
          (make-due!)
          (intake/retry-pass! t)
          (end-turn! c (:target (the-record)) :failed)
          (intake/retry-pass! t))
        (let [r (the-record) w (ws/find-by-ref :brian :notion "BR-9")]
          (is (= :exhausted (:state r)))
          (is (= (:id w) (:owner r)) "the owner is the workstream ensure-workstream! answers")
          (is (= (last (:blockers r)) (pipeline/owed-blocker :brian (:id w)))))))))

(def ^:private triage (assoc watched :name :triage-new :skill :triage-bug))

(deftest an-exhausted-triage-answered-try-again-is-attempted-again
  (with-home
    (fn [c]
      (retry/register-settled! :triage-bug work/triage-settled?)
      (let [t (tbp triage)]
        (deliver! "page-1@E1")
        (intake/dispatch-claims! t)
        (fail-through-cap! c t)
        (let [r (the-record)]
          (is (= :exhausted (:state r)))
          (is (false? (work/triage-settled? :brian (:payload r) (retry/caused-seqs r [] []))))
          (ws/append-entry! :brian (:owner r) {:kind :blocker-answered}
                            (pr-str {:format :blocker-answered :blocker-seq (last (:blockers r))
                                     :letter "A" :label "Try again" :summary "Attempt it again."}))
          (let [k     (wcore/ws-key :brian (:owner r))
                turns (turns-of c k)
                sent  (count @(:sent c))]
            (intake/retry-pass! t)
            (let [r' (the-record)]
              (is (= :pending (:state r')) "its own blocker and answer settle nothing")
              (is (= 1 (:attempts r')) "a renewed budget, and a further attempt made at once")
              (is (= 3 (:ordinal r')) "under the next ordinal, never one an earlier attempt used")
              (is (true? (:awaiting? r')))
              (let [new-sent (drop sent @(:sent c))]
                (is (some #(= "fire/brian/triage-new/event/page-1@E1/attempt/3" (:key %)) new-sent))
                (is (not-any? #(re-find #"/attempt/[12]$" (str (:key %))) new-sent)
                    "no key an earlier attempt committed is sent again"))
              (let [fresh (remove turns (turns-of c k))]
                (is (= 1 (count fresh)) "the renewed attempt actually runs: a new turn in the core")
                (is (= fresh [(:turn (:target r'))]) "and it is the turn the record awaits")))))))))

(deftest try-again-clicked-on-the-dashboard-renews-the-attempts
  ;; The gate records a branch clicked with its letter and label, which is what the retry pass
  ;; reads. Recorded as its words alone, a Try again clicked there read as no branch at all: the
  ;; reaction stayed :exhausted and the person was asked the same question again.
  (with-home
    (fn [c]
      (retry/register-settled! :triage-bug work/triage-settled?)
      (let [t (tbp triage)]
        (deliver! "page-1@E1")
        (intake/dispatch-claims! t)
        (fail-through-cap! c t)
        (let [r (the-record)
              n (last (:blockers r))]
          (is (= :exhausted (:state r)))
          (is (= n (pipeline/owed-blocker :brian (:owner r))))
          (is (= :answered-unresumed
                 (:decision (with-redefs [work/live-session-names (constantly #{})]
                              (work/resolve-gate! :brian (:owner r) :option-a {:seq n})))))
          (is (= {:letter "A" :label "Try again" :summary "Try again"}
                 (select-keys (last (ws/entries-of :brian (:owner r) :blocker-answered)) [:letter :label :summary]))
              "the branch, recorded as the branch")
          (let [blockers (count (ws/entries-of :brian (:owner r) :blocker))]
            (intake/retry-pass! t)
            (let [r' (the-record)]
              (is (= :pending (:state r')) "Try again renews the reaction's attempts")
              (is (= 1 (:attempts r')) "and a further attempt is made at once")
              (is (= blockers (count (ws/entries-of :brian (:owner r) :blocker)))
                  "the person is not asked again"))))))))

(deftest let-it-be-clicked-on-the-dashboard-drops-the-reaction
  (with-home
    (fn [c]
      (retry/register-settled! :triage-bug work/triage-settled?)
      (let [t (tbp triage)]
        (deliver! "page-1@E1")
        (intake/dispatch-claims! t)
        (fail-through-cap! c t)
        (let [r (the-record)]
          (with-redefs [work/live-session-names (constantly #{})]
            (work/resolve-gate! :brian (:owner r) :option-b {:seq (last (:blockers r))}))
          (intake/retry-pass! t)
          (is (= :dropped (:state (the-record)))))))))

(deftest closing-the-owner-settles-a-pending-reaction
  (with-home
    (fn [c]
      (let [t (tbp watched)]
        (deliver! "page-1@E1")
        (intake/dispatch-claims! t)
        (end-turn! c (:target (the-record)) :failed)
        (intake/retry-pass! t)
        (make-due!)
        (let [owner (:owner (the-record))
              sent  (count @(:sent c))]
          (work/core-resolve! :brian owner :done nil)
          (intake/retry-pass! t)
          (is (= :settled (:state (the-record))))
          (is (not-any? #(re-find #"/attempt/" (str (:key %))) (drop sent @(:sent c)))
              "no attempt was sent")
          (is (empty? (ws/entries-of :brian owner :blocker)) "and no blocker"))))))

(defn- deliver-as! [event-id]
  (sources/emit-broadcast! {:type :test-src :source-config {:type :test-src :view :bugs :project :brian}
                            :event-id event-id :payload {:id "BR-9" :title "Crash"}}))

(defn- unit-turns [c ws-id unit]
  (->> (vals (:jobs (get @(:states c) (wcore/ws-key :brian ws-id))))
       (filter #(= unit (:unit %))) (map :id) set))

(deftest a-real-change-takes-over-a-retry-while-the-older-triage-is-open-and-idle
  (with-home
    (fn [c]
      (retry/register-settled! :triage-bug work/triage-settled?)
      ;; The triage gate, as it answers a ticket whose triage unit is still open: underway. It
      ;; refuses every first fire here, so whatever runs for the item got past it by supersession.
      (with-redefs [nido.coordinator.record.tickets/gate-decision (fn [_ _] :skip-active)]
      (let [t (tbp triage)]
        (with-redefs [nido.coordinator.record.tickets/gate-decision (fn [_ _] :spawn)]
          (deliver-as! "page-1@E1")
          (intake/dispatch-claims! t))
        (let [old (the-record) {:keys [ws-id unit]} (:target old)]
          (end-turn! c (:target old) :failed)
          (intake/retry-pass! t)
          (is (= :open (get-in @(:states c) [(wcore/ws-key :brian ws-id) :units unit :status]))
              "the failed triage's unit is still open, and idle")
          (deliver-as! "page-1@E2")
          (intake/dispatch-claims! t)
          (let [newer (retry/record "brian" "triage-new" "page-1@E2")]
            (is (= :superseded (:state (retry/record "brian" "triage-new" "page-1@E1"))))
            (is (= :pending (:state newer)))
            (is (= [unit (:owner old)] [(:unit (:target newer)) (:owner newer)])
                "the newer identity takes over the older reaction's unit and owner"))
          (let [before (unit-turns c ws-id unit)]
            (intake/retry-pass! t)
            (let [newer (retry/record "brian" "triage-new" "page-1@E2")]
              (is (= 1 (:ordinal newer)) "attempted at once, the unit being idle and unsettled")
              (is (some #(= "fire/brian/triage-new/event/page-1@E2/attempt/1" (:key %)) @(:sent c)))
              (is (= 1 (count (remove before (unit-turns c ws-id unit))))
                  "as a new turn on the older reaction's unit"))
            (is (= 1 (count (vals (:units (get @(:states c) (wcore/ws-key :brian ws-id))))))
                "no second unit opened"))))))))

(deftest a-real-change-is-not-refused-by-the-first-fire-checks-but-a-first-fire-still-is
  (with-home
    (fn [c]
      (let [t (tbp watched)]
        (deliver-as! "page-1@E1")
        (intake/dispatch-claims! t)
        (let [old (the-record)]
          (end-turn! c (:target old) :failed)
          (intake/retry-pass! t)
          (testing "over a pending retry, the newer identity is not answered :running"
            (deliver-as! "page-1@E2")
            (intake/dispatch-claims! t)
            (is (= :superseded (:state (retry/record "brian" "watch" "page-1@E1"))))
            (intake/retry-pass! t)
            (is (= 1 (:ordinal (retry/record "brian" "watch" "page-1@E2")))))
          (testing "with no pending or exhausted retry of the item, an identity is a first fire"
            (retry/settle! (retry/record "brian" "watch" "page-1@E2"))
            (let [sent (count @(:sent c))]
              (deliver-as! "page-1@E3")
              (intake/dispatch-claims! t)
              (is (nil? (retry/record "brian" "watch" "page-1@E3"))
                  "open-fire!'s :running answer refuses it while the unit is open: nothing armed")
              (is (not-any? #(re-find #"page-1@E3" (str (:key %))) (drop sent @(:sent c)))
                  "and nothing sent to the core"))))))))

(deftest a-real-change-under-an-open-breaker-still-replaces-the-older-retry
  (with-home
    (fn [c]
      (let [t (tbp watched)]
        (deliver-as! "page-1@E1")
        (intake/dispatch-claims! t)
        (end-turn! c (:target (the-record)) :failed)
        (intake/retry-pass! t)
        (make-due!)
        (with-redefs [nido.coordinator.daemon.breakers/tripped? (constantly true)]
          (deliver-as! "page-1@E2")
          (intake/dispatch-claims! t)
          (intake/retry-pass! t)
          (is (= :superseded (:state (retry/record "brian" "watch" "page-1@E1")))
              "the older retry is replaced, so it is never attempted after the newer change")
          (is (= 0 (:ordinal (retry/record "brian" "watch" "page-1@E2")))
              "the newer attempt is what the breaker holds back"))
        (intake/retry-pass! t)
        (is (= 1 (:ordinal (retry/record "brian" "watch" "page-1@E2"))) "and it runs once the breaker closes")
        (is (zero? (:ordinal (retry/record "brian" "watch" "page-1@E1"))))))))

(deftest a-repeat-starts-no-second-retry
  (with-home
    (fn [c]
      (let [t   (tbp watched)
            ;; Routing reads an envelope's identity from its top-level :id, as the queue writes it.
            env {:id        "page-1@E1"
                 :broadcast {:type :test-src :source-config {:type :test-src :view :bugs :project :brian}
                             :event-id "page-1@E1" :payload {:id "BR-9" :title "Crash"}}}]
        (deliver-as! "page-1@E1")
        (intake/dispatch-claims! t)
        (end-turn! c (:target (the-record)) :failed)
        (intake/retry-pass! t)
        (make-due!)
        (intake/retry-pass! t)
        (let [r    (the-record)
              sent (count @(:sent c))]
          (is (= 1 (:ordinal r)))
          ;; The envelope dispatched again, as a restart does with a claimed one.
          (let [said (with-out-str (intake/dispatch! env t) (intake/dispatch! env t))]
            (is (= 2 (count (re-seq #"repeat — starts nothing page-1@E1" said)))
                "each repeat is answered by real-change-supersedes' replay branch"))
          (is (= 1 (count (retry/records))) "one record for the identity")
          (is (= r (the-record)) "the record is untouched: no budget renewed, no ordinal reset")
          (is (= sent (count @(:sent c))) "the repeat sends nothing to the core"))))))

(deftest a-replaced-retrys-question-is-answered-by-the-next-pass
  (with-home
    (fn [c]
      (let [t (tbp watched)]
        (deliver-as! "page-1@E1")
        (intake/dispatch-claims! t)
        (fail-through-cap! c t)
        (let [old   (the-record)
              owner (:owner old)
              kept  (last (:blockers old))]
          (is (= :exhausted (:state old)))
          (is (= kept (pipeline/owed-blocker :brian owner)) "its question is on Needs you")
          (deliver-as! "page-1@E2")
          (intake/dispatch-claims! t)
          (testing "a crash after the newer record's write leaves the older file stale; the pass heals it"
            (#'retry/update-record! "brian" "watch" "page-1@E1" #(assoc % :state :exhausted))
            (is (= :superseded (:state (first (filter #(= "page-1@E1" (:identity %)) (retry/records)))))
                "read as superseded from the newer record's write on"))
          (intake/retry-pass! t)
          (is (= :superseded (:state (retry/record "brian" "watch" "page-1@E1"))))
          (let [answers (filter #(= kept (:blocker-seq %)) (ws/entries-of :brian owner :blocker-answered))]
            (is (= 1 (count answers)) "answered once")
            (is (= :nido (:by (first answers))))
            (is (nil? (:grants (first answers))) "carrying no grants")
            (is (re-find #"page-1@E2" (:summary (first answers))) "naming the newer identity"))
          (is (not= kept (pipeline/owed-blocker :brian owner)) "no stale question stays on Needs you")
          (intake/retry-pass! t)
          (is (= 1 (count (filter #(= kept (:blocker-seq %))
                                  (ws/entries-of :brian owner :blocker-answered))))
              "a later pass answers nothing twice"))))))

(deftest a-replaced-retrys-unkept-question-is-answered-too
  ;; [real-change-supersedes]: a stop after the exhaustion blocker was written, before its seq was
  ;; kept, leaves the question on Needs you with only the record's ask key naming it. Superseded
  ;; then, it is still answered — found by that key — and no stale question stays.
  (with-home
    (fn [c]
      (let [t (tbp watched)]
        (deliver-as! "page-1@E1")
        (intake/dispatch-claims! t)
        (fail-through-cap! c t)
        (let [r     (the-record)
              owner (:owner r)
              asked (last (ws/entries-of :brian owner :blocker))]
          (#'retry/update-record! (:project r) (:trigger r) (:identity r)
                                  #(assoc % :blockers [] :asking (get-in asked [:retry :key])))
          (is (= (:seq asked) (pipeline/owed-blocker :brian owner)))
          (deliver-as! "page-1@E2")
          (intake/dispatch-claims! t)
          (intake/retry-pass! t)
          (is (:stale-answered? (retry/record "brian" "watch" "page-1@E1")))
          (is (= 1 (count (filter #(= (:seq asked) (:blocker-seq %))
                                  (ws/entries-of :brian owner :blocker-answered))))
              "the unkept question is answered, as nido")
          (is (not= (:seq asked) (pipeline/owed-blocker :brian owner))
              "no stale question stays on Needs you"))))))

(deftest a-newer-triage-is-not-settled-by-the-older-reactions-ask
  ;; The older triage exhausted its budget: its blocker and the supersession's answer stand on the
  ;; owner the newer identity takes over. They are the retry rule's own entries, so they settle
  ;; nothing — the newer change is attempted, not read as settled by them.
  (with-home
    (fn [c]
      (retry/register-settled! :triage-bug work/triage-settled?)
      (let [t (tbp triage)]
        (deliver-as! "page-1@E1")
        (intake/dispatch-claims! t)
        (fail-through-cap! c t)
        (let [old (the-record)]
          (is (= :exhausted (:state old)))
          (deliver-as! "page-1@E2")
          (intake/dispatch-claims! t)
          (intake/retry-pass! t)
          (let [newer (retry/record "brian" "triage-new" "page-1@E2")]
            (is (= ["brian|triage-new|page-1@E1"] (:lineage newer)))
            (is (= :pending (:state newer)) "not settled by the older reaction's ask and its answer")
            (is (= 1 (:ordinal newer)) "attempted")))))))

(deftest an-ask-a-stop-left-unkept-is-found-again-not-asked-twice
  (with-home
    (fn [c]
      (let [t (tbp watched)]
        (deliver! "page-1@E1")
        (intake/dispatch-claims! t)
        (fail-through-cap! c t)
        (let [r     (the-record)
              owner (:owner r)
              kept  (first (:blockers r))]
          ;; The host stopped after the blocker's append committed, before its seq was kept: the
          ;; record still owes the ask it wrote (:asking, the blocker's own key).
          (#'retry/update-record! (:project r) (:trigger r) (:identity r)
                                  #(assoc % :blockers []
                                          :asking (get-in (last (ws/entries-of :brian owner :blocker)) [:retry :key])))
          (intake/retry-pass! t)
          (is (= 1 (count (ws/entries-of :brian owner :blocker))) "one question on the owner")
          (is (= [kept] (:blockers (the-record))) "the one already written is the one kept"))))))

(deftest an-interrupted-exhaustion-settled-meanwhile-is-not-asked
  (with-home
    (fn [c]
      (let [t (tbp watched)]
        (deliver! "page-1@E1")
        (intake/dispatch-claims! t)
        ;; A stop between the outcome at the cap and its ask leaves the record :at-cap? pending.
        (with-redefs [intake/ask-exhausted! (fn [_] (throw (ex-info "stopped" {})))]
          (fail-through-cap! c t))
        (is (:at-cap? (the-record)))
        (retry/register-settled! :fix (fn [_ _ _] true))
        (try (intake/retry-pass! t)
             (is (= :settled (:state (the-record))) "settled meanwhile, it is settled")
             (is (empty? (ws/entries-of :brian (:owner (the-record)) :blocker)) "and nobody is asked")
             (finally (retry/register-settled! :fix nil)))))))

(deftest a-ref-less-fire-dispatched-again-finds-the-workstream-it-made
  (with-home
    (fn [_]
      (let [t (tbp (dissoc watched :retry))]
        (is (= :delivered (sources/emit-broadcast! {:type :test-src :event-id "msg-1" :payload {:title "No ref"}
                                                    :source-config {:type :test-src :view :bugs :project :brian}})))
        (let [env  (first (nido.coordinator.source.queue/drain!))
              _    (intake/dispatch! env t)
              made (ws/project-records :brian)]
          (is (= 1 (count made)))
          ;; Dispatched again whole, as a restart does with an envelope it left claimed.
          (intake/dispatch! env t)
          (is (= (map :id made) (map :id (ws/project-records :brian)))
              "the replay finds the workstream its first dispatch made, and makes none"))))))

(deftest a-second-exhaustion-a-stop-cut-short-is-asked-not-renewed-by-the-first-answer
  ;; "Try again" renewed the budget; the renewed budget exhausted too, and the host stopped after
  ;; recording that and before keeping the new ask. The earlier answer stands on the record's
  ;; last kept blocker — it must not renew this budget: the owed ask is put instead.
  (with-home
    (fn [c]
      (let [t (tbp watched)]
        (deliver! "page-1@E1")
        (intake/dispatch-claims! t)
        (fail-through-cap! c t)
        (let [r1 (the-record) owner (:owner r1) b1 (last (:blockers r1))]
          (ws/append-entry! :brian owner {:kind :blocker-answered}
                            (pr-str {:format :blocker-answered :blocker-seq b1
                                     :letter "A" :label "Try again" :summary "Attempt it again."}))
          (intake/retry-pass! t)
          (is (= :pending (:state (the-record))))
          (with-redefs [intake/keep-blocker! (fn [& _] (throw (ex-info "stopped" {})))]
            (dotimes [_ 3]
              (when (= :pending (:state (the-record)))
                (end-turn! c (:target (the-record)) :failed)
                (intake/retry-pass! t)
                (make-due!)
                (intake/retry-pass! t))))
          (is (= :exhausted (:state (the-record))) "the renewed budget exhausted")
          (is (= [b1] (:blockers (the-record))) "its ask not yet kept")
          (intake/retry-pass! t)
          (let [r (the-record)]
            (is (= :exhausted (:state r)) "not renewed by the first budget's answer")
            (is (= 2 (count (:blockers r))))
            (is (= 2 (count (ws/entries-of :brian owner :blocker))) "the owed ask is put, once")
            (is (= (last (:blockers r)) (pipeline/owed-blocker :brian owner)))))))))

(deftest a-replay-of-a-fire-whose-unit-ended-reopens-nothing
  (with-home
    (fn [_]
      (let [t (tbp (dissoc watched :retry))]
        (deliver! "page-1@E1")
        (let [env (first (nido.coordinator.source.queue/drain!))]
          (intake/dispatch! env t)
          (let [w (ws/find-by-ref :brian :notion "BR-9")]
            (work/core-resolve! :brian (:id w) :done nil)
            (is (:closed? (wcore/state :brian (:id w))))
            (intake/dispatch! env t)
            (is (:closed? (wcore/state :brian (:id w)))
                "dispatched again, the fire finds its own ended unit and writes nothing")))))))

(deftest two-queue-triggers-pen-a-ref-less-event-each
  (with-home
    (fn [_]
      (let [pen (fn [n] (-> watched (dissoc :retry) (assoc :name n :intake :queue)))
            t   (tbp (pen :pen-a) (pen :pen-b))]
        (sources/emit-broadcast! {:type :test-src :event-id "msg-1" :payload {:title "No ref"}
                                  :source-config {:type :test-src :view :bugs :project :brian}})
        (let [env (first (nido.coordinator.source.queue/drain!))]
          (intake/dispatch! env t)
          (is (= #{:pen-a :pen-b} (set (map #(-> % :intake :trigger) (ws/project-records :brian))))
              "each trigger's pen is its own")
          (intake/dispatch! env t)
          (is (= 2 (count (ws/project-records :brian))) "and dispatched again, each finds its own"))))))

(deftest an-unkept-triage-ask-does-not-settle-its-own-reaction
  ;; The host stopped after appending the exhaustion blocker and before keeping its seq. The
  ;; blocker is the rule's own, known by its key: it must not read as the triage having moved on.
  (with-home
    (fn [c]
      (retry/register-settled! :triage-bug work/triage-settled?)
      (let [t (tbp triage)]
        (deliver! "page-1@E1")
        (intake/dispatch-claims! t)
        (with-redefs [retry/blocker-kept! (fn [& _] (throw (ex-info "stopped" {})))]
          (fail-through-cap! c t))
        (let [r (the-record)]
          (is (= :exhausted (:state r)))
          (is (empty? (:blockers r)) "its ask written, not kept")
          (intake/retry-pass! t)
          (let [r' (the-record)]
            (is (= :exhausted (:state r')) "not settled by its own unkept ask")
            (is (= 1 (count (:blockers r'))))
            (is (= 1 (count (ws/entries-of :brian (:owner r') :blocker))) "the written ask is the one kept")))))))

(deftest a-fire-whose-unit-opened-before-a-stop-is-armed-on-replay-past-the-triage-gate
  (with-home
    (fn [_]
      (retry/register-settled! :triage-bug work/triage-settled?)
      (let [t (tbp triage)]
        (deliver! "page-1@E1")
        (let [env (first (nido.coordinator.source.queue/drain!))]
          ;; The unit opened; the host stopped before its retry was armed.
          (with-redefs [nido.coordinator.record.tickets/gate-decision (fn [_ _] :spawn)
                        retry/arm!                                    (fn [_] (throw (ex-info "stopped" {})))]
            (is (thrown? Exception (intake/dispatch! env t))))
          (is (nil? (the-record)))
          ;; Dispatched again, the gate now sees the investigating unit as underway.
          (with-redefs [nido.coordinator.record.tickets/gate-decision (fn [_ _] :skip-active)]
            (intake/dispatch! env t))
          (let [r (the-record)]
            (is (= :pending (:state r)) "the replay completed its dispatch: the reaction is armed")
            (is (= 1 (count (vals (:units (wcore/state :brian (:owner r))))))
                "on the unit the first dispatch opened")))))))

(deftest a-reaction-is-read-by-its-units-latest-turn-not-the-one-its-target-names
  (with-home
    (fn [c]
      (let [w (ws/create! :brian {})
            k (wcore/ws-key :brian (:id w))
            spec {:executor :claude :instructions "go"}]
        (fake-core/seed! c :brian (:id w) [{:command :open-unit :unit "u1" :project "brian" :goal "g"}])
        (step! c k "u1" [{:command :start-job :job "t1" :unit "u1" :spec spec}
                         {:command :record-outcome :job "t1" :outcome :failed}
                         {:command :start-job :job "t2" :unit "u1" :spec spec}
                         {:command :record-outcome :job "t2" :outcome :completed}])
        (let [reading (work/reaction-reading :brian {:kind :unit :ws-id (:id w) :unit "u1" :turn "t1"})]
          (is (:idle? reading))
          (is (= :completed (:outcome reading))
              "a turn that succeeded after the failed one the target names is how the reaction ended"))))))

(deftest a-refused-attempt-is-decided-afresh-once-the-unit-can-take-it
  (with-home
    (fn [c]
      (let [t (tbp watched)]
        (deliver! "page-1@E1")
        (intake/dispatch-claims! t)
        (let [{:keys [target]} (the-record)
              k (wcore/ws-key :brian (:ws-id target))]
          (end-turn! c target :failed)
          (intake/retry-pass! t)
          (make-due!)
          (swap! (:states c) assoc-in [k :units (:unit target) :session] {:status :starting})
          (intake/retry-pass! t)
          (is (= 0 (:attempts (the-record))) "refused — the session not ready — the attempt is not counted")
          (swap! (:states c) assoc-in [k :units (:unit target) :session] {:status :ready :cwd "/w"})
          (intake/retry-pass! t)
          (is (= 1 (:attempts (the-record)))
              "once the session is ready the core decides the attempt afresh, not by its recorded refusal")
          (is (some #(.startsWith ^String % (str (:unit target) " attempt 1 ")) (turns-of c k))))))))

(deftest an-attempt-cut-off-after-its-admission-keeps-the-command-and-target-it-chose
  (with-home
    (fn [c]
      (let [t (tbp watched)]
        (deliver! "page-1@E1")
        (intake/dispatch-claims! t)
        (let [{:keys [target]} (the-record)
              k (wcore/ws-key :brian (:ws-id target))]
          (end-turn! c target :failed)
          (intake/retry-pass! t)
          (make-due!)
          (with-redefs [retry/attempted! (fn [& _] (throw (ex-info "stopped" {})))]
            (intake/retry-pass! t))
          (let [turn (first (filter #(.startsWith ^String % (str (:unit target) " attempt 1 ")) (turns-of c k)))]
            (is (some? turn) "the attempt's turn was admitted before the stop")
            (end-turn! c {:kind :unit :ws-id (:ws-id target) :unit (:unit target) :turn turn} :failed)
            (step! c k (:unit target) [{:command :retract-unit-goal :unit (:unit target)}])
            (intake/retry-pass! t)
            (is (= 1 (:attempts (the-record))))
            (is (= {:unit (:unit target) :turn turn} (select-keys (:target (the-record)) [:unit :turn]))
                "dispatched again, it records the turn it admitted, not a unit the core never made")))))))

(defn- stopped-after-admission!
  "Deliver, fail the first reaction of `trigger` and stop the host just after the core admitted its
   first retry, before the record counted it. Answers that attempt's planned target."
  [c trigger]
  (deliver! "page-1@E1")
  (intake/dispatch-claims! (tbp trigger))
  (end-turn! c (:target (the-record)) :failed)
  (intake/retry-pass! (tbp trigger))
  (make-due!)
  (with-redefs [retry/attempted! (fn [& _] (throw (ex-info "stopped" {})))]
    (intake/retry-pass! (tbp trigger)))
  (is (= 0 (:ordinal (the-record))) "admitted, not yet counted")
  (get-in (the-record) [:plans [1 0] :target]))

(deftest an-attempt-cut-off-after-its-admission-is-counted-whatever-became-of-it
  ;; [failed-reaction-retried] [retry-state-durable]: the ordinal counts every attempt admitted.
  (doseq [trigger [watched watched-run]]
    (testing (str (:name trigger) ": it succeeded meanwhile")
      (with-home
        (fn [c]
          (let [planned (stopped-after-admission! c trigger)]
            (end-turn! c planned :completed)
            (intake/retry-pass! (tbp trigger))
            (is (= [:settled 1 1 planned] ((juxt :state :ordinal :attempts :target) (the-record))))))))
    (testing (str (:name trigger) ": it still runs, and is awaited")
      (with-home
        (fn [c]
          (let [planned (stopped-after-admission! c trigger)]
            (intake/retry-pass! (tbp trigger))
            (is (= [:pending true 1 1 planned]
                   ((juxt :state :awaiting? :ordinal :attempts :target) (the-record)))))))))
  (testing "its owner closed meanwhile"
    (with-home
      (fn [c]
        (let [planned (stopped-after-admission! c watched)]
          (close-owner! c planned)
          (intake/retry-pass! (tbp watched))
          (is (= [:settled 1 1] ((juxt :state :ordinal :attempts) (the-record))))))))
  (testing "a newer change took the reaction over meanwhile"
    (with-home
      (fn [c]
        (let [planned (stopped-after-admission! c watched)]
          (deliver! "page-1@E2")
          (intake/dispatch-claims! (tbp watched))
          (let [[old new] (map #(retry/record :brian :watch %) ["page-1@E1" "page-1@E2"])]
            (is (= [:superseded 1] ((juxt :state :ordinal) old)))
            (is (= planned (:target new)) "and what it takes over is the attempt really made")))))))

(deftest an-attempt-planned-but-never-admitted-is-not-counted
  (with-home
    (fn [c]
      (deliver! "page-1@E1")
      (intake/dispatch-claims! (tbp watched))
      (let [first-target (:target (the-record))]
        (end-turn! c first-target :failed)
        (intake/retry-pass! (tbp watched))
        (make-due!)
        (with-redefs [wcore/act! (fn [& _] (throw (ex-info "stopped" {})))]
          (intake/retry-pass! (tbp watched)))
        (is (some? (get-in (the-record) [:plans [1 0]])))
        (close-owner! c first-target)
        (intake/retry-pass! (tbp watched))
        (is (= [:settled 0 0] ((juxt :state :ordinal :attempts) (the-record))))))))

(deftest a-run-attempt-cut-off-before-its-command-starts-the-run-it-recorded
  (with-home
    (fn [c]
      (let [t (tbp watched-run)]
        (deliver! "page-1@E1")
        (intake/dispatch-claims! t)
        (end-turn! c (:target (the-record)) :failed)
        (intake/retry-pass! t)
        (make-due!)
        (with-redefs [work/start-reaction! (fn [& _] (throw (ex-info "stopped" {})))]
          (intake/retry-pass! t))
        (let [planned (get-in (the-record) [:plans [1 0] :target :run-id])]
          (is (string? planned) "the attempt's run was chosen and recorded before the stop")
          ;; The trigger's prefix changed while the host was down.
          (intake/retry-pass! (tbp (assoc watched-run :session-name-prefix "other-")))
          (is (= 1 (:attempts (the-record))))
          (is (= planned (:run-id (:target (the-record)))))
          (is (some? (:unit-of-work (:state (wcore/request! {:op :state :ws (core-client/unit-of-work-key :brian planned)}))))
              "the run started is the one it recorded, not one the current prefix names"))))))

(deftest a-fire-the-core-committed-nothing-for-is-dispatched-again
  (with-home
    (fn [_c]
      (let [t (tbp watched) request! wcore/request!]
        (deliver! "page-1@E1")
        (with-redefs [wcore/request! (fn [req] (if (= :command (:op req)) {:error :boom} (request! req)))]
          (intake/dispatch-claims! t))
        (is (nil? (the-record)) "nothing was opened, so nothing is armed")
        (intake/dispatch-claims! t)
        (is (some? (the-record)) "the envelope was not retired: dispatched again, its unit opened")))))

(deftest a-run-fire-cut-off-before-arming-arms-the-run-its-key-admitted
  (with-home
    (fn [c]
      (let [t (tbp (assoc watched-run :session-name-prefix "groom-"))]
        (deliver! "page-1@E1")
        (with-redefs [retry/arm! (fn [& _] (throw (ex-info "stopped" {})))]
          (intake/dispatch-claims! t))
        (let [[[k st]] (seq @(:states c))
              admitted (get-in st [:unit-of-work :id])]
          (is (some? admitted) "the run was admitted before the stop")
          (is (nil? (the-record)))
          ;; The trigger's prefix changed while the host was down.
          (intake/dispatch-claims! (tbp (assoc watched-run :session-name-prefix "other-")))
          (is (= admitted (:run-id (:target (the-record)))) "armed on the run its key admitted")
          (is (= 1 (count @(:states c))) "no second run")
          (is (= (str "work:brian/" admitted) k)))))))
