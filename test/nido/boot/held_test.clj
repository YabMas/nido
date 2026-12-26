(ns nido.boot.held-test
  "A first fire an open breaker holds back is stored, not dropped: clearing the breaker fires
   nothing; a person's Fire is released once by the intake host's next pass and a Discard never
   is; the held event dispatched again stores and starts nothing; a newer change to the item
   supersedes the held fire."
  (:require
   [babashka.fs :as fs]
   [clojure.test :refer [deftest is testing]]
   [nido.boot.intake :as intake]
   [nido.coordinator.daemon.breakers :as breakers]
   [nido.coordinator.daemon.halt :as halt]
   [nido.coordinator.daemon.held-fires :as held]
   [nido.coordinator.lane.reaction-retry :as retry]
   [nido.coordinator.record.state :as cstate]
   [nido.coordinator.source.registry :as sources]
   [nido.coordinator.work :as work]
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

(def ^:private watched
  {:name :watch :skill :fix :payload "{{event/id}}" :source {:type :test-src :view :bugs}
   :limits {:budget "1h"}})

(def ^:private tbp {:brian [watched]})

(defn- deliver! [event-id br]
  (sources/emit-broadcast! {:type :test-src :source-config {:type :test-src :view :bugs :project :brian}
                            :event-id event-id :payload {:id br :title "Crash"}}))

(defn- envelope [event-id br]
  {:id event-id
   :broadcast {:type :test-src :source-config {:type :test-src :view :bugs :project :brian}
               :payload {:id br :title "Crash"}}})

(defn- fire-commands
  "The commands the core was sent under `event-id`'s fire key."
  [c event-id]
  (filter #(= (str "fire/brian/watch/event/" event-id) (:key %)) @(:sent c)))

(defn- pass! []
  (intake/dispatch-claims! tbp)
  (intake/retry-pass! tbp)
  (intake/held-pass! tbp))

(deftest a-fire-an-open-breaker-holds-back-is-stored-and-fired-only-by-a-persons-decision
  (with-home
    (fn [c]
      (breakers/disable-by-user! :brian :watch "paused")
      (deliver! "page-1@E1" "BR-1")
      (deliver! "page-2@E1" "BR-2")
      (pass!)
      (testing "held, not dropped, and nothing started"
        (is (= :held (:state (held/record :brian :watch "page-1@E1"))))
        (is (= {:id "BR-1" :title "Crash"} (:payload (held/record :brian :watch "page-1@E1"))))
        (is (= "BR-1" (:ref (held/record :brian :watch "page-1@E1"))))
        (is (empty? @(:states c)))
        (is (empty? (retry/records)) "holding arms no retry"))
      (breakers/enable! :brian :watch)
      (pass!)
      (testing "clearing the breaker fires nothing; both still await a decision"
        (is (= #{"page-1@E1" "page-2@E1"} (set (map :identity (held/awaiting)))))
        (is (empty? @(:states c))))
      (held/decide! :brian :watch "page-1@E1" :fire)
      (held/decide! :brian :watch "page-2@E1" :discard)
      (pass!)
      (testing "the fired one is dispatched once by the next pass, under its own identity"
        (is (= :fired (:state (held/record :brian :watch "page-1@E1"))))
        (is (seq (fire-commands c "page-1@E1")))
        (let [n (count (fire-commands c "page-1@E1"))]
          (pass!)
          (pass!)
          (is (= n (count (fire-commands c "page-1@E1"))) "no later pass fires it again")))
      (testing "the discarded one never fires"
        (is (= :discarded (:state (held/record :brian :watch "page-2@E1"))))
        (is (empty? (fire-commands c "page-2@E1"))))
      (is (empty? (held/awaiting))))))

(deftest a-held-fires-envelope-dispatched-again-stores-and-starts-nothing
  (with-home
    (fn [c]
      (breakers/disable-by-user! :brian :watch "paused")
      (intake/dispatch! (envelope "page-1@E1" "BR-1") tbp)
      (let [before (held/record :brian :watch "page-1@E1")]
        (intake/dispatch! (envelope "page-1@E1" "BR-1") tbp)
        (is (= before (held/record :brian :watch "page-1@E1")) "no second record, nor a rewritten one"))
      (testing "with the breaker closed too"
        (breakers/enable! :brian :watch)
        (intake/dispatch! (envelope "page-1@E1" "BR-1") tbp)
        (is (= :held (:state (held/record :brian :watch "page-1@E1"))))
        (is (empty? @(:states c)) "nothing started for it without a person's Fire"))
      (testing "nor once it was fired and released"
        (held/decide! :brian :watch "page-1@E1" :fire)
        (intake/held-pass! tbp)
        (let [n (count (fire-commands c "page-1@E1"))]
          (intake/dispatch! (envelope "page-1@E1" "BR-1") tbp)
          (is (= n (count (fire-commands c "page-1@E1")))))))))

(deftest a-fired-record-waits-while-its-breaker-is-open-again
  (with-home
    (fn [c]
      (breakers/disable-by-user! :brian :watch "paused")
      (intake/dispatch! (envelope "page-1@E1" "BR-1") tbp)
      (breakers/enable! :brian :watch)
      (held/decide! :brian :watch "page-1@E1" :fire)
      (breakers/disable-by-user! :brian :watch "paused again")
      (intake/held-pass! tbp)
      (is (= :firing (:state (held/record :brian :watch "page-1@E1"))))
      (is (empty? @(:states c)))
      (testing "the breaker opening between the pass's look and the dispatch leaves it :firing"
        (breakers/enable! :brian :watch)
        (let [seen (atom 0)]
          (with-redefs [breakers/tripped? (fn [_ _] (pos? (swap! seen inc)) (> @seen 1))]
            (intake/held-pass! tbp)))
        (is (= :firing (:state (held/record :brian :watch "page-1@E1"))))
        (is (empty? @(:states c))))
      (testing "and it is released once the breaker closes"
        (intake/held-pass! tbp)
        (is (= :fired (:state (held/record :brian :watch "page-1@E1"))))
        (is (seq (fire-commands c "page-1@E1")))))))

(deftest a-newer-change-to-the-item-supersedes-its-held-fire
  (with-home
    (fn [c]
      (breakers/disable-by-user! :brian :watch "paused")
      (intake/dispatch! (envelope "page-1@E1" "BR-1") tbp)
      (intake/dispatch! (envelope "page-1@E2" "BR-1") tbp)
      (is (= :superseded (:state (held/record :brian :watch "page-1@E1"))))
      (is (= "page-1@E2" (:superseded-by (held/record :brian :watch "page-1@E1"))))
      (is (= ["page-1@E2"] (map :identity (held/awaiting))) "one fire per item is offered")
      (testing "a newer change with the breaker closed supersedes a :firing record and fires itself"
        (breakers/enable! :brian :watch)
        (held/decide! :brian :watch "page-1@E2" :fire)
        (intake/dispatch! (envelope "page-1@E3" "BR-1") tbp)
        (is (= :superseded (:state (held/record :brian :watch "page-1@E2"))))
        (intake/held-pass! tbp)
        (is (empty? (fire-commands c "page-1@E2")) "the older state is never released")
        (is (seq (fire-commands c "page-1@E3")))))))

(deftest a-dry-run-fire-under-an-open-breaker-is-only-said
  (with-home
    (fn [_c]
      (breakers/disable-by-user! :brian :watch "paused")
      (intake/dispatch! (envelope "page-1@E1" "BR-1") {:brian [(assoc watched :dry-run? true)]})
      (is (nil? (held/record :brian :watch "page-1@E1"))))))

;; [a-halt-stops-the-releases-under-way]
(deftest a-halt-recorded-between-two-releases-leaves-the-second-to-be-released-after-resume
  (with-home
    (fn [_]
      (breakers/disable-by-user! :brian :watch "paused")
      (doseq [n [1 2]]
        (intake/dispatch! (envelope (str "page-" n "@E1") (str "BR-" n)) tbp)
        (held/decide! :brian :watch (str "page-" n "@E1") :fire))
      (breakers/enable! :brian :watch)
      (let [open   work/open-reaction!
            states (fn [] (sort (map #(:state (held/record :brian :watch %)) ["page-1@E1" "page-2@E1"])))]
        (with-redefs [work/open-reaction! (fn [routed] (let [r (open routed)] (halt/halt! {:source :user}) r))]
          (intake/held-pass! tbp))
        (is (= [:fired :firing] (states)))
        (testing "one recorded after the pass looked at a record, before it opened anything, stops that one too"
          (halt/resume!)
          (let [looks (atom 0)]
            (with-redefs [halt/halted? (fn [] (< 1 (swap! looks inc)))]
              (intake/held-pass! tbp)))
          (is (= [:fired :firing] (states))))
        (intake/held-pass! tbp)
        (is (= [:fired :fired] (states)))))))
