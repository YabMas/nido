(ns nido.boot.retry-test
  "The retry rule beside the once-only intake: an opted-in reaction that failed is attempted
   again while its event stays admitted once; past the cap it is put to the person on its owner;
   a closed owner settles it; a newer identity for the item supersedes it."
  (:require
   [babashka.fs :as fs]
   [clojure.test :refer [deftest is testing]]
   [nido.boot.intake :as intake]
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
  (let [k    (if (= :run kind) (core-client/run-key :brian run-id) (wcore/ws-key :brian ws-id))
        u    (if (= :run kind) run-id unit)
        st   (get @(:states c) k)
        spec (or (get-in st [:turns turn :spec]) {:executor :claude :instructions "go"})]
    (step! c k u (concat (when-not (get-in st [:turns turn])
                           [{:command :start-turn :turn turn :unit u :spec spec}])
                         [{:command :record-outcome :turn turn :outcome outcome}]))))

(defn- the-record [] (first (retry/records)))

(defn- make-due! []
  ;; The delay has elapsed: due now.
  (let [r (the-record)]
    (#'retry/update-record! (:project r) (:trigger r) (:identity r)
                            #(cond-> % (:due-at %) (assoc :due-at "2000-01-01T00:00:00Z")))))

(defn- turns-of [c k] (set (keys (:turns (get @(:states c) k)))))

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
          (is (contains? (turns-of c k) (str (:unit target) " attempt 1"))
              "the attempt is a new turn on the reaction's own unit")
          (testing "the attempt is keyed by its target, the identity and its number"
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
          (is (false? (work/triage-settled? :brian (:payload r) (retry/caused-seqs r []))))
          (ws/append-entry! :brian (:owner r) {:kind :blocker-answered}
                            (pr-str {:format :blocker-answered :blocker-seq (last (:blockers r))
                                     :letter "A" :label "Try again" :summary "Attempt it again."}))
          (intake/retry-pass! t)
          (is (= :pending (:state (the-record))) "its own blocker and answer settle nothing")
          (is (= 1 (:attempts (the-record))) "a fresh count, and a further attempt made at once")
          (is (true? (:awaiting? (the-record)))))))))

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

(deftest a-new-identity-supersedes-a-pending-retry
  (with-home
    (fn [c]
      (let [t (tbp watched)]
        (deliver! "page-1@E1")
        (intake/dispatch-claims! t)
        (let [old (the-record)]
          (end-turn! c (:target old) :failed)
          (intake/retry-pass! t)
          ;; Its unit closed, the item's next change opens a reaction of its own.
          (swap! (:states c) update (wcore/ws-key :brian (:owner old))
                 (fn [st] (update st :units update-vals #(assoc % :status :closed))))
          (deliver! "page-1@E2")
          (intake/dispatch-claims! t)
          (is (= :superseded (:state (retry/record "brian" "watch" "page-1@E1"))))
          (is (= :pending (:state (retry/record "brian" "watch" "page-1@E2")))))))))
