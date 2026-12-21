(ns nido.coordinator.record.rebases-test
  "What a commit says about a moved main, read off its events and the state it left. The log's own
   read is tested beside the store (test-jvm)."
  (:require [clojure.test :refer [deftest is]]
            [nido.coordinator.record.rebases :as sut]))

(defn- facts [events state] (#'sut/facts {:ws "nido/w" :at 5 :events events :state state}))

(deftest a-turn-is-a-moved-main-s-only-when-it-heard-nothing-else
  (let [turn  (fn [& hears] {:event :job-started :job "j" :unit nil :hears (vec hears)})
        alone (fn [e] (map :moved-main-alone? (:turns (facts [e] {}))))]
    (is (= [true] (alone (turn "#1.0 main-moved"))))
    (is (= [true] (alone (turn "#1.0 main-moved" "#2.0.1 rebase-handed-over"))))
    (is (= [false] (alone (turn "#1.0 main-moved" "#2.0 job-ended u 1"))))
    (is (= [false] (alone (turn))))
    (is (= [] (alone (assoc (turn "#1.0 main-moved") :unit "u"))) "a unit's turn is no conductor's")))

(deftest a-rebase-is-the-core-s-only-when-its-entry-says-so
  (let [state {:mains {"nido" {:commit "c2" :observed-at 3}} :units {"u" {:id "u" :project "nido" :status :open :base "c2"}}}
        entry (fn [e] {:event :entry-appended :row {:kind :rebased} :content (pr-str (merge {:format :rebased :unit "u" :onto "c2"} e))})
        made  {:event :rebase-recorded :unit "u" :onto "c2"}]
    (is (= [{:unit "u" :onto "c2" :how :rebased :by :core :observed-at 3}]
           (:recorded (facts [made (entry {:by :core :checked? false})] state))))
    (is (= [:agent] (map :by (:recorded (facts [made (entry {})] state)))))
    (is (= [:core] (map :by (:recorded (facts [made {:event :entry-appended :row {:kind :rebased :unit "u" :by :core}}] state))))
        "the log keeps a :rebased entry's row and not its content: the row says who made it")
    (is (= [[:failed :agent]] (map (juxt :how :by) (:recorded (facts [{:event :rebase-failure-recorded :unit "u" :onto "c2"}] state)))))))

(deftest what-is-owed-and-each-unit-s-main-are-read-off-the-state
  (let [f (facts [] {:mains {"nido" {:commit "c2" :observed-at 3}}
                     :units {"u" {:id "u" :project "nido" :status :open :base "c1"} "v" {:id "v" :project "brian" :status :open}}})]
    (is (= [{:unit "u" :onto "c2" :by :core}] (:owed f)))
    (is (= {"u" "c2" "v" nil} (:mains f)))))

(deftest a-rebase-overtaken-while-it-ran-keeps-when-its-own-main-moved
  ;; [figures-give-the-delay-to-the-rebase]: main moved to c1, then to c2 while the rebase onto c1 ran
  (let [observed (-> {}
                     (#'sut/seen {:events [{:event :main-moved-noted :project "nido" :commit "c1" :observed-at 3}]})
                     (#'sut/seen {:events [{:event :main-moved-noted :project "nido" :commit "c2" :observed-at 7}]}))
        state    {:mains {"nido" {:commit "c2" :observed-at 7}} :units {"u" {:id "u" :project "nido" :status :open :base "c1"}}}
        f        (#'sut/facts observed {:ws "nido/w" :at 9 :events [{:event :rebase-recorded :unit "u" :onto "c1"}] :state state})]
    (is (= [3] (map :observed-at (:recorded f))))))

(deftest a-main-that-moved-away-and-back-is-timed-from-its-move-back
  ;; [figures-give-the-delay-to-the-rebase]: main to c1 at 100, c2 at 200, c1 again at 300
  (let [note     (fn [o c t] (#'sut/seen o {:events [{:event :main-moved-noted :project "nido" :commit c :observed-at t}]}))
        observed (-> {} (note "c1" 100) (note "c1" 105) (note "c2" 200) (note "c1" 300))
        state    {:mains {"nido" {:commit "c1" :observed-at 300}} :units {"u" {:id "u" :project "nido" :status :open :base "c2"}}}
        at       (fn [t] (map :observed-at (:recorded (#'sut/facts observed {:ws "nido/w" :at t :events [{:event :rebase-recorded :unit "u" :onto "c1"}] :state state}))))]
    (is (= [300] (at 350)) "the rebase answers the move back")
    (is (= [100] (at 150)) "another stream's later note of one move is that move")))

(deftest an-agent-s-job-started-as-the-owed-rebase-is-handed-to-one
  ;; [figures-give-the-share-an-agent-was-needed-for]: history from before the core handed rebases over
  (let [state {:mains {"nido" {:commit "c2" :observed-at 3}} :units {"u" {:id "u" :project "nido" :status :open :base "c1"}}}
        job   (fn [spec] {:event :job-started :job "j" :unit "u" :spec spec})]
    (is (= [{:unit "u" :onto "c2"}] (:handed (facts [(job {:executor :claude :rebase-onto "c2"})] state))))
    (is (= [] (:handed (facts [(job {:executor :claude})] state))) "a turn that is no rebase is none")
    (is (= [] (:handed (facts [(job {:executor :command :job-type :core-rebase :rebase-onto "c2"})] state)))
        "the core's own rebase was handed to no agent")))
