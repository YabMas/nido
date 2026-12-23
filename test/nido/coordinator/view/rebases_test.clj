(ns nido.coordinator.view.rebases-test
  "The rebase figures, over transactions made by deciding commands: no store is read here (the log's
   own read is tested beside the store)."
  (:require [clojure.test :refer [deftest is testing]]
            [nido.coordinator.view.rebases :as sut]))

(defn- st
  "What is owed once `main` is noted and units stand on `units` ({unit base})."
  [main units & {:keys [by] :or {by :core}}]
  {:owed  (vec (for [[u base] units :when (not= base main)] {:unit u :onto main :by by}))
   :mains (into {} (for [[u _] units] [u main]))})

(defn- tx [at recorded state] (merge {:ws "nido/w" :at at :turns [] :recorded recorded} state))

(defn- rebased [unit onto by] [{:unit unit :onto onto :how :rebased :by by :observed-at (parse-long (subs onto 1))}])

(defn- figures [from to txs]
  (#'sut/answered (reduce #'sut/counted (#'sut/started from to) txs)))

(def ^:private moves
  [(tx 100 [] (st "c100" {"u" "c0"}))
   (tx 150 (rebased "u" "c100" :agent) (st "c100" {"u" "c100"}))          ; an agent's, 50 after
   (tx 200 [] (st "c200" {"u" "c100"}))
   (tx 300 [] (st "c300" {"u" "c100"}))                                 ; c200 overtaken
   (tx 310 (rebased "u" "c300" :core) (st "c300" {"u" "c300"}))         ; the core's, 10 after
   (tx 400 [] (st "c400" {"u" "c300"}))
   (tx 410 [] (st "c400" {"u" "c300"} :by :agent))
   (tx 500 [] (st "c500" {"u" "c300"}))])                               ; handed over, then overtaken

(deftest each-owed-rebase-is-counted-once-with-how-it-ended
  (is (= {:all 5 :rebased 2 :failed 0 :overtaken 2 :dropped 0 :open 1 :answered 3 :agent 2 :agent-share (double 2/5)}
         (:owed (figures 0 1000 moves))))
  (is (= {:rebases 2 :median-ms 10 :p90-ms 50} (:delay (figures 0 1000 moves)))))

(deftest a-rebase-an-agent-recorded-was-handed-to-one
  (testing "history from before the core handed rebases over: owed as the core's, made by an agent"
    (let [f (figures 0 1000 [(tx 100 [] (st "c100" {"u" "c0"}))
                             (tx 150 (rebased "u" "c100" :agent) (st "c100" {"u" "c100"}))])]
      (is (= [1 1.0] [(get-in f [:owed :agent]) (get-in f [:owed :agent-share])]))))
  (testing "history from before the core handed rebases over: an agent's Job started as it, still open"
    (let [f (figures 0 1000 [(tx 100 [] (st "c100" {"u" "c0"}))
                             (assoc (tx 150 [] (st "c100" {"u" "c0"})) :handed [{:unit "u" :onto "c100"}])])]
      (is (= [1 1 1.0] [(get-in f [:owed :open]) (get-in f [:owed :agent]) (get-in f [:owed :agent-share])]))))
  (testing "and one overtaken before it recorded anything"
    (let [f (figures 0 1000 [(tx 100 [] (st "c100" {"u" "c0"}))
                             (assoc (tx 150 [] (st "c100" {"u" "c0"})) :handed [{:unit "u" :onto "c100"}])
                             (tx 200 [] (st "c200" {"u" "c0"}))])]
      (is (= [1 1 (double 1/2)] [(get-in f [:owed :overtaken]) (get-in f [:owed :agent]) (get-in f [:owed :agent-share])]))))
  (testing "and one an agent failed was handed to one too"
    (let [f (figures 0 1000 [(tx 100 [] (st "c100" {"u" "c0"}))
                             (tx 150 [{:unit "u" :onto "c100" :how :failed :by :agent}] {:owed [] :mains {"u" "c100"}})])]
      (is (= [1 1 1.0] [(get-in f [:owed :failed]) (get-in f [:owed :agent]) (get-in f [:owed :agent-share])])))))

(deftest a-main-that-moves-away-and-back-is-owed-anew
  (let [txs [(tx 100 [] (st "c100" {"u" "c0"} :by :agent))
             (tx 150 (rebased "u" "c100" :agent) (st "c100" {"u" "c100"}))
             (tx 200 [] (st "c200" {"u" "c100"}))
             (tx 210 (rebased "u" "c200" :core) (st "c200" {"u" "c200"}))
             (tx 300 [] (st "c100" {"u" "c200"}))]]
    (testing "the first rebase onto it keeps its end, and the agent it was handed to is not the second's"
      (is (= {:all 3 :rebased 2 :open 1 :agent 1 :agent-share (double 1/3)}
             (select-keys (:owed (figures 0 1000 txs)) [:all :rebased :open :agent :agent-share]))))
    (testing "a window holding only the return counts it"
      (is (= {:all 1 :open 1 :agent 0} (select-keys (:owed (figures 250 1000 txs)) [:all :open :agent]))))
    (testing "one overtaken is owed anew too"
      (is (= {:all 3 :overtaken 2 :open 1}
             (select-keys (:owed (figures 0 1000 [(tx 100 [] (st "c100" {"u" "c0"})) (tx 200 [] (st "c200" {"u" "c0"}))
                                                  (tx 300 [] (st "c100" {"u" "c0"}))]))
                          [:all :overtaken :open]))))))

(deftest a-rebase-owed-again-within-one-move-is-the-same-one
  (let [f (figures 0 1000 [(tx 100 [] (st "c100" {"u" "c0"}))
                           (tx 150 [] {:owed [] :mains {"u" "c100"}})      ; its change waits in the landing queue
                           (tx 200 [] (st "c100" {"u" "c0"}))])]
    (is (= {:all 1 :dropped 0 :open 1} (select-keys (:owed f) [:all :dropped :open])))))

(deftest a-window-counts-what-began-in-it-and-nothing-after-it
  (is (= {:all 2 :rebased 1 :overtaken 1 :open 0} (select-keys (:owed (figures 200 400 moves)) [:all :rebased :overtaken :open])))
  (is (= (figures 200 400 moves) (figures 200 400 (take 5 moves))) "read later, the same window answers the same")
  (testing "a rebase owed before the window and made in it gives its delay, and is not owed anew"
    (let [f (figures 120 200 moves)]
      (is (= [1 0] [(get-in f [:delay :rebases]) (get-in f [:owed :all])])))))

(deftest turns-are-counted-in-the-window-they-started-in
  (let [t (fn [at & alone] {:ws "nido/w" :at at :turns (mapv (fn [a] {:moved-main-alone? a}) alone)})]
    (is (= {:all 3 :moved-main-alone 2} (:turns (figures 5 10 [(t 4 true) (t 5 true false) (t 9 true) (t 10 true)]))))
    (is (= {:all 1 :moved-main-alone 1} (:turns (figures 5 10 [(t 5) (t nil true)])))
        "a commit with no time is of the one before it")))

(deftest no-record-is-no-figure
  (let [f (figures 0 10 [])]
    (is (= [nil nil nil nil] [(:since f) (get-in f [:delay :median-ms]) (get-in f [:delay :p90-ms]) (get-in f [:owed :agent-share])]))))
