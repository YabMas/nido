(ns nido.coordinator.reading.relation.board-test
  "A workstream's status and its board row, as the relations hold them, against the readings asked over
   its whole state and ledger."
  (:require
   [clojure.test :refer [deftest is testing]]
   [nido.core.derived :as derived]
   [nido.test.relations :as r]))

(def ^:private k "p/ws-a")

(def ^:private question
  {:question "Ship it?" :explored "Looked at it." :recommendation "Yes"
   :options [{:option "Yes" :consequence "It ships."} {:option "No" :consequence "It waits."}]})

(defn- a-command
  "What a unit, its turns, an ask, a grant or a stage of the recipe writes."
  [rng w]
  (let [u    (r/pick rng ["u" "v"])
        job  (r/pick rng ["j1" "j2" "j3"])
        [e c] (r/an-entry rng w k)]
    (case (int (r/pick rng (range 22)))
      0 [k {:command :open-unit :unit u :project "p" :goal "g"}]
      1 [k {:command :hold-unit :unit u}]
      2 [k (merge {:command :record-provision-outcome :unit u :attempt "p1" :want :up}
                  (r/pick rng [{:outcome :failed :detail {:message "pg would not start"}}
                               {:outcome :done :cwd (str r/home "/sessions/p/s")}
                               {:outcome :done :cwd "/w"}]))]
      3 [k {:command :give-grant :grant :merge :by "person" :position (r/pick rng (range 1 9))}]
      4 [k {:command :spend-grant :grant :merge}]
      5 [k {:command :take-review-claim :loop "l1" :kind :diff-review :target "t" :lease-ms 1000000}]
      6 [k {:command :release-review-claim :loop "l1"}]
      7 [k (when (zero? (r/pick rng (range 20))) {:command :close-workstream :by "person"})]
      8 [k {:command :start-job :job job :unit (r/pick rng [nil u]) :spec {:executor :fake :instructions "i"}}]
      9 [k {:command :record-outcome :job job :attempt 1 :outcome (r/pick rng [:completed :failed :asked])
            :call (assoc question :id "call-1")}]
      10 [k {:command :raise-operator-ask :ask "a1" :binds #{job} :content question}]
      11 [k {:command :answer-operator-ask :ask "a1" :answer {:option "Yes"} :by :person}]
      [e c])))

(deftest a-status-and-a-row-are-the-readings-whatever-is-written
  (let [seen (atom #{})]
    (doseq [seed [1 2 3 4]]
      (r/call-in-world
       (fn [w]
         (r/commit! w k (r/born "p" {:qa nil :landing :push-main})
                    (r/append {:format :intent :goal "g" :done-when ["d"]})
                    (r/append r/baseline)
                    (r/append {:format :baseline-review :verdict :sufficient :baseline-seq 2 :reason "ok"})
                    (r/append r/design)
                    (r/append {:format :design-cleared :design {:seq 4}})
                    {:command :open-unit :unit "u" :project "p" :goal "g"})
         (r/a-walk w seed 120 a-command
                   (fn [i]
                     (swap! seen conj (get-in (first (r/rows w :pipeline {:ws k})) [:status :position :at]))
                     (is (= [] (r/differences w)) (str "seed " seed " at " i))))
         (is (= {} (r/undeclared w))))))
    (is (< 5 (count @seen)) (pr-str @seen))))

(deftest a-ledger-that-cannot-be-read-says-so-and-stops-nothing-else
  (r/call-in-world
   (fn [w]
     (r/commit! w k (r/born "p" {:qa nil :landing :push-main})
                (r/append {:format :intent :goal "g" :done-when ["d"]})
                (r/append {:format :findings :not "a round"}))
     (is (= [] (r/differences w)))
     (is (= :unreadable-ledger (get-in (first (r/rows w :pipeline {:ws k})) [:unreadable :reason])))
     (is (= :unreadable-ledger (get-in (first (r/rows w :board-row {:ws k})) [:unreadable :reason])))
     (testing "and another workstream is placed as ever"
       (r/commit! w "p/ws-b" (r/born "p" {:qa nil :landing :push-main}))
       (is (some? (:entry (first (r/rows w :board-row {:ws "p/ws-b"})))))))))

(deftest every-relation-that-reads-an-entry-is-declared-to
  (is (every? derived/relations derived/entry-readers)))

(deftest a-queued-change-has-its-place-among-every-projects
  (r/call-in-world
   (fn [w]
     (doseq [[ws at] [["p/a" 7] ["q/a" 5] ["p/b" 9]]]
       (r/commit! w ws (r/born (subs ws 0 1) {:qa nil :landing :push-main})
                  {:command :open-unit :unit "u" :project (subs ws 0 1) :goal "g"}
                  {:command :give-grant :grant :merge :by "person" :position at})
       (is (= [] (r/differences w))))
     (let [places #(into {} (map (juxt :ws (juxt :position :of))) (r/rows w :landing-order))
           on-row #((juxt :position :of) (get-in (first (r/rows w :board-row {:ws %})) [:entry :row :queued-landing]))]
       (is (= {"q/a" [1 3] "p/a" [2 3] "p/b" [3 3]} (places)))
       (is (= [2 3] (on-row "p/a")))
       (testing "one leaving moves those behind it, whichever project it is of"
         (r/commit! w "q/a" {:command :close-workstream :by "person" :stop? true})
         (is (= {"p/a" [1 2] "p/b" [2 2]} (places)))
         (is (= [1 2] (on-row "p/a")))
         (is (= [] (r/differences w))))))))

(deftest a-finished-workstream-winds-down-while-a-session-of-it-is-up
  (r/call-in-world
   (fn [w]
     (let [winds #(map (juxt :ws (comp :sessions :wind)) (r/rows w :winding-down))
           up    (fn [project] {:command :open-session :session {:id "s1" :project project :instance-id "s1"}})
           joins {:command :record-session-member :name "s" :member {:lite? true}}]
       (r/commit! w k (r/born "p" {:qa nil :landing :push-main})
                  {:command :open-unit :unit "u" :project "p" :goal "g"}
                  {:command :record-provision-outcome :unit "u" :attempt "p1" :want :up :outcome :done
                   :session-name "s" :cwd (str r/home "/sessions/p/s")})
       (r/commit! w "session:p/s1" (up "p") joins)
       (is (= [["p" "s"]] (map (juxt :project :name) (r/rows w :live-session))))
       (is (empty? (winds)) "it is not finished")
       (r/commit! w k (r/append {:format :closed :outcome :done :by :nido}))
       (is (= [[k ["s"]]] (winds)))
       (is (= [] (r/differences w)))
       (testing "not for a session of that name in another project"
         (r/commit! w "session:p/s1" {:command :record-session-member-left :name "s"})
         (r/commit! w "session:q/s1" (up "q") joins)
         (is (empty? (winds)))
         (is (= [] (r/differences w))))))))
