(ns nido.coordinator.lane.reaction-retry-test
  "The retry rule's own state: a policy from a trigger's declaration, a delay doubling to its
   ceiling, one durable record per (project, trigger, identity), an attempt counted once under
   an ordinal never reset, and a newer identity superseding an older one in one write."
  (:require
   [babashka.fs :as fs]
   [clojure.test :refer [deftest is testing use-fixtures]]
   [nido.coordinator.lane.reaction-retry :as retry]
   [nido.coordinator.record.state :as cstate]
   [nido.platform.core :as core]))

(use-fixtures :each
  (fn [t] (let [d (fs/create-temp-dir)]
            (with-redefs [core/nido-root (fn [] (str d))]
              (cstate/ensure-dirs!) (t)))))

(def ^:private reaction
  {:project :brian :trigger :triage-new :identity "page-1@E1" :ref "BR-9" :payload {:id "BR-9"}
   :skill :triage-bug :policy (retry/policy true) :target {:kind :unit} :owner "ws-1"})

(deftest a-declaration-is-a-policy
  (is (nil? (retry/policy nil)) "no :retry, no retry")
  (is (= {:attempts 5 :backoff-ms 300000 :ceiling-ms 7200000} (retry/policy true)))
  (is (= {:attempts 2 :backoff-ms 1000 :ceiling-ms 7200000} (retry/policy {:attempts 2 :backoff "1s"}))))

(deftest the-delay-doubles-to-its-ceiling
  (let [p (retry/policy true)]
    (is (= [300000 600000 1200000 2400000 4800000 7200000]
           (mapv #(retry/delay-ms p %) [1 2 3 4 5 6])))))

(deftest arming-twice-is-one-record-and-an-attempt-counts-once
  (let [r (retry/arm! reaction)]
    (is (= r (retry/arm! (assoc reaction :owner "other"))) "a fire dispatched again arms nothing twice")
    (is (= 1 (count (retry/records))))
    (is (= :owed (retry/ended! r :failed :failed)))
    (is (nil? (retry/ended! r :failed :failed)) "an outcome heard twice is heard once")
    (let [{:keys [record attempt]} (first (retry/due (+ (System/currentTimeMillis) 400000)))]
      (is (= 1 attempt))
      (retry/attempted! record 1 {:kind :unit :turn "u attempt 1"})
      (retry/attempted! record 1 {:kind :unit :turn "u attempt 1"})
      (is (= 1 (:attempts (retry/record "brian" "triage-new" "page-1@E1")))))))

(deftest a-renewed-budget-keeps-the-ordinal
  (let [r (retry/arm! (assoc reaction :policy (retry/policy {:attempts 1})))]
    (retry/ended! r :failed :failed)
    (let [{:keys [record attempt]} (first (retry/due (+ (System/currentTimeMillis) 400000)))]
      (retry/attempted! record attempt {:kind :unit :turn "t1"}))
    (is (= :exhausted (retry/ended! (retry/record "brian" "triage-new" "page-1@E1") :failed :failed)))
    (retry/exhausted! (retry/record "brian" "triage-new" "page-1@E1") "ws-1")
    (is (= :pending (retry/answered! (retry/record "brian" "triage-new" "page-1@E1") "Try again")))
    (let [rec (retry/record "brian" "triage-new" "page-1@E1")]
      (is (= [0 1] [(:attempts rec) (:ordinal rec)]) "the budget renewed, the ordinal kept")
      (is (= 2 (:attempt (first (retry/due)))) "the next attempt takes an ordinal never used"))))

(deftest supersede-arms-the-newer-record-in-the-write-that-replaces-the-older
  (let [r (retry/arm! reaction)]
    (retry/exhausted! r "ws-1")
    (retry/blocker-kept! r 7)
    (let [newer (retry/supersede! (-> reaction (dissoc :target :owner) (assoc :identity "page-1@E2")))]
      (is (= ["page-1@E1"] (:supersedes newer)))
      (is (= [{:kind :unit} "ws-1"] [(:target newer) (:owner newer)]) "it takes over target and owner")
      (is (= [:pending false 0] [(:state newer) (:awaiting? newer) (:ordinal newer)]))
      (is (= 1 (:attempt (first (retry/due)))) "its first attempt is due at once"))
    (let [old (retry/record "brian" "triage-new" "page-1@E1")]
      (is (= [:superseded "page-1@E2" [7]] [(:state old) (:superseded-by old) (:blockers old)])
          "the older record keeps the blocker the intake host still answers"))
    (is (nil? (retry/supersede! (assoc reaction :identity "page-1@E3" :ref nil)))
        "an item with no ref is superseded by nothing")))

(deftest the-rule-leaves-out-what-it-caused
  (let [r (assoc (retry/arm! reaction) :blockers [7 9])]
    (is (= #{7 9 10} (retry/caused-seqs r [] [{:seq 10 :blocker-seq 9} {:seq 11 :blocker-seq 3}])))
    (testing "an ask the rule wrote and did not keep is its own, known by its key"
      (is (= #{7 9 12 13}
             (retry/caused-seqs r [{:seq 12 :retry {:key (str "brian|triage-new|" (:identity r) "#2")}}
                                   {:seq 14 :retry {:key "brian|triage-new|other#0"}}
                                   {:seq 15}]
                                [{:seq 13 :blocker-seq 12}]))))))
