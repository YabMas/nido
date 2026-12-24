(ns nido.core.fold-test
  (:require [clojure.test :refer [deftest is]]
            [nido.core.facts :as facts]
            [nido.core.fold :as fold]))

(deftest a-family-a-newer-release-recorded-folds-to-nothing
  ;; A release rolled back to replays every row of the log a newer one wrote to: a family it does
  ;; not know must fold to no event rather than stop the core from opening.
  (is (= [] (fold/row-events {:f :a-family-from-a-newer-release :ws "s" :tx 1 :i 0 :x 1})))
  (let [acc (fold/apply-row nil {:f :a-family-from-a-newer-release :ws "s" :tx 1 :i 0})]
    (is (= [] (:events acc)) "and a row of it changes nothing the stream holds")))

(deftest the-facts-the-readings-need-fold-back-to-the-events-that-recorded-them
  (is (= [{:event :recipe-bound :qa :browser :landing :push-main :by :backfill}]
         (fold/row-events {:f :recipe-bound :ws "p/w" :tx 1 :i 0 :qa :browser :landing :push-main :by :backfill})))
  (is (= [{:event :recipe-bound :landing :pr-auto :by :opened}]
         (fold/row-events {:f :recipe-bound :ws "p/w" :tx 1 :i 0 :landing :pr-auto :by :opened}))
      "a binding declaring no QA keeps none")
  (is (= [{:event :running-release-recorded :release "r1"}]
         (fold/row-events {:f :running-release :ws "core:release" :tx 1 :i 0 :release "r1"})))
  (is (= [{:event :triggers-recorded :project "nido" :triggers [{:name "nightly" :enabled? true :schedule {:at "00:00"}}]}]
         (fold/row-events {:f :triggers-loaded :ws "core:triggers" :tx 1 :i 0 :project "nido"
                           :triggers [{:name "nightly" :enabled? true :schedule {:at "00:00"}}]})))
  (is (= [{:event :session-named :unit "u" :name "feat"}]
         (fold/row-events {:f :session-name :ws "p/w" :tx 1 :i 0 :unit "u" :name "feat"}))))

(deftest what-a-down-leaves-of-a-chat-is-kept-by-its-fact
  (let [facts (fn [e] (for [[f row] (#'facts/event-rows {} {} e (fn [v] v))]
                        (merge (facts/prune row) {:f f :ws "session:p/i" :tx 1 :i 0})))
        back  (fn [e] (mapcat fold/row-events (facts e)))]
    (doseq [e [{:event :session-down :at 5}
               {:event :session-down :at 5 :chat :kept}
               {:event :session-down :at 5 :chat "session:p/j"}
               {:event :session-down :at 5 :chat "session:p/j" :dirs ["/a"]}
               {:event :chat-enclosure-opened :at 5 :enclosure {:id "e"}}
               {:event :chat-enclosure-opened :at 5 :enclosure {:id "e"}
                :moved {:from {:session "s" :left-at 4} :dirs ["/a"] :windows [{:since 3 :conversations #{"c"}}]}}]]
      (is (= [e] (back e))))))

(deftest a-closes-outcome-is-kept-by-its-fact
  (is (= [{:event :workstream-closed :outcome :between-phases}]
         (fold/row-events {:f :ws-lifecycle :ws "p/w" :tx 1 :i 0 :how :closed :outcome :between-phases})))
  (is (= [{:event :workstream-closed}] (fold/row-events {:f :ws-lifecycle :ws "p/w" :tx 1 :i 0 :how :closed}))
      "a row an older release wrote names none"))

(deftest a-repeat-names-an-entry-without-its-content
  ;; [commands-are-keyed]
  (doseq [k [:closed :landing :note :rebased]
          :let [row {:f :ledger-entry :ws "p/w" :tx 1 :i 0 :seq 3 :kind k :at "t" :ext "edn" :row {} :content "digest"
                     :step (when (= :landing k) :submitted) :unit (when (= :rebased k) "u") :onto (when (= :rebased k) "c")}
                told (binding [fold/*fetch* {"digest" "{:format :closed :outcome :done}"}] (fold/row-events row))]]
    (is (= {:event :entry-appended :row {:seq 3 :kind k :at "t" :ext "edn"}} (last told)))
    (is (not-any? :content told))))

(deftest a-close-is-folded-from-the-log-with-the-outcome-its-entry-names
  (let [row  {:f :ledger-entry :ws "p/w" :tx 1 :i 0 :seq 1 :kind :closed :at "t" :row {} :content "digest"}
        read (fn [content] (binding [fold/*fetch* {"digest" content}] (:state (fold/apply-row nil row))))]
    (is (= :between-phases (:closed-as (read "{:format :closed :outcome :between-phases}"))))
    (is (nil? (:closed-as (read "closed, in words"))) "an entry that is no record names none")))
