(ns nido.core.buffer-test
  (:require [clojure.test :refer [deftest is testing]]
            [clojure.string :as str]
            [nido.core.ask-tool :as ask-tool]
            [nido.core.buffer :as b]
            [nido.core.domain :as d]
            [nido.test.sessions :as sessions]))

(def spec {:executor :fake :instructions "i"})
(def opts {:spec-fn (fn [_ws job _state items] {:executor :fake :instructions (str job " hears " (count items))})
           :max-failures 3})

(defn- state-after-from [s commands]
  (reduce (fn [s c]
            (if (:session-cwd c)
              (sessions/settle s [c])
              (let [c (cond-> c (= :inbox (:hears c)) (assoc :hears (vec (keys (:inbox s)))))
                    [s2 _ r] (d/step s c)]
                (assert (nil? r) (pr-str r c))
                s2)))
          s commands))

(defn- state-after [commands] (state-after-from d/empty-state commands))

(defn- refusal* [s c] (:reason (nth (d/step s c) 2)))

(deftest an-outcome-wakes-the-conductor-to-hear-the-whole-inbox
  (let [s (state-after [{:command :open-unit :unit "u" :project "p" :goal "g" :session-cwd "/w"}
                        {:command :start-job :job "t" :unit "u" :spec spec}
                        {:command :record-outcome :job "t" :outcome :asked :call {:id "c" :question "Go?"}}])
        [wake & more] (b/decisions opts "ws" s 7)]
    (is (nil? more))
    (is (= {:key "buffer/wake/conductor-7" :ws "ws"
            :command {:command :start-job :job "conductor-7" :unit nil :hears (vec (keys (:inbox s)))
                      :spec {:executor :fake :instructions "conductor-7 hears 1"}}}
           wake))
    (testing "nothing more while a conductor job runs"
      (is (empty? (b/decisions opts "ws" (first (d/step s (:command wake))) 8))))
    (testing "the same state seen twice issues the same keyed command"
      (is (= [wake] (b/decisions opts "ws" s 7))))))

(deftest a-conductor-s-ask-goes-to-the-person-and-its-answer-resumes-it
  (let [s (state-after [{:command :start-job :job "k" :unit nil :spec spec}
                        {:command :record-outcome :job "k" :outcome :asked
                         :call {:id "c" :question "open unit b?" :explored "x" :options [{:option "yes" :consequence "That is what happens."} {:option "no" :consequence "That is what happens."}] :recommendation "yes"}}])
        [raise] (b/decisions opts "ws" s 3)]
    (is (= {:command :raise-operator-ask :ask "ask k c" :binds ["k"] :concerns nil
            :content {:question "open unit b?" :explored "x" :options [{:option "yes" :consequence "That is what happens."} {:option "no" :consequence "That is what happens."}] :recommendation "yes"}}
           (:command raise)))
    (let [s2 (state-after-from s [(:command raise) {:command :answer-operator-ask :ask "ask k c" :answer "yes"}])]
      (is (= [{:command :resume-job :job "k"}] (map :command (b/decisions opts "ws" s2 5)))))))

(deftest a-conductor-s-several-questions-reach-the-person-as-written
  (let [qs [{:question "a?" :options [{:option "x" :consequence "That is what happens." :recommended true}]} {:question "b?" :options [{:option "y" :consequence "That is what happens."}]}]
        s  (state-after [{:command :start-job :job "k" :unit nil :spec spec}
                         {:command :record-outcome :job "k" :outcome :asked
                          :call {:id "c" :question "Two decisions?" :explored "x" :questions qs :recommendation "x"}}])
        [raise] (b/decisions opts "ws" s 3)]
    (is (= {:question "Two decisions?" :explored "x" :questions qs :recommendation "x"}
           (get-in raise [:command :content])))))

(deftest failing-conductor-turns-stop-the-waking
  (let [s (state-after (concat [{:command :open-unit :unit "u" :project "p" :goal "g" :session-cwd "/w"}
                                {:command :start-job :job "t" :unit "u" :spec spec}
                                {:command :record-outcome :job "t" :outcome :completed}]
                               (mapcat (fn [i] (let [k (str "k" i)]
                                                 [{:command :start-job :job k :unit nil :spec spec :hears :inbox}
                                                  {:command :record-outcome :job k :outcome :failed}]))
                                       (range 3))))]
    (is (= 3 (:conductor-failures s)))
    (is (seq (:inbox s)) "what they heard is back in the inbox")
    (is (= [:raise-conductor-stop] (map (comp :command :command) (b/decisions opts "ws" s 9)))
        "nothing wakes the conductor again: the person is asked instead")))

(defn- exhausted-conductor-turns
  "One Dispose Job k whose first `n` Attempts the host refused, the first admitted at `at` and each
   later one as its backoff ends: [state, when the last was refused]."
  [n at]
  (loop [s (state-after [{:command :open-unit :unit "u" :project "p" :goal "g" :session-cwd "/w"}
                         {:command :start-job :job "t" :unit "u" :spec spec}
                         {:command :record-outcome :job "t" :outcome :completed}
                         {:command :start-job :job "k" :unit nil :spec spec :hears :inbox :now at}])
         i 0 now at]
    (if (= i n)
      [s now]
      (let [s (state-after-from s [{:command :admit-job :job "k" :now now}
                                   {:command :record-outcome :job "k" :outcome :failed :now now
                                    :detail {:reason :resource-exhausted :at now}}])]
        (if (= (inc i) n)
          [s now]
          (recur s (inc i) (:conductor-retry-at s)))))))

(deftest an-exhausted-unit-turn-goes-to-its-conductor
  ;; [an-exhausted-unit-turn-goes-to-its-conductor]
  (let [s (state-after [{:command :open-unit :unit "u" :project "p" :goal "g" :session-cwd "/w"}
                        {:command :start-job :job "t" :unit "u" :spec spec :now 1000}
                        {:command :admit-job :job "t" :now 1000}
                        {:command :record-outcome :job "t" :outcome :failed :now 2000
                         :detail {:reason :resource-exhausted :at 2000}}])
        t (get-in s [:jobs "t"])]
    (is (= :failed (:status t)) "handled like any failed Job of the unit")
    (is (some #(and (= :job-ended (:kind %)) (= "t" (:job %)) (= :failed (:outcome %))) (vals (:inbox s)))
        "the conductor hears it ended failed")
    (is (= {:reason :resource-exhausted :at 2000} (:detail (peek (get-in t [:machine :attempts]))))
        "the detail stays on its Attempt")
    (is (nil? (:conductor-retry-at s)) "no backoff applies")))

(deftest a-conductor-the-host-refuses-backs-off-and-is-not-stopped
  (let [[s at] (exhausted-conductor-turns 3 1000000)
        k      (get-in s [:jobs "k"])]
    (is (= 0 (:conductor-failures s)) "a refused run is not the conductor failing")
    (is (= 3 (:conductor-exhaustions s)))
    (is (= (+ at (d/exhaustion-backoff-ms 3)) (:conductor-retry-at s)))
    (is (seq (:inbox s)) "what it heard is back in the inbox")
    (is (= [:running :pending 4 3] [(:status k) (get-in k [:machine :state]) (:attempt k)
                                    (count (get-in k [:machine :attempts]))])
        "its Job stays open, Pending its fourth Attempt: no new Job, no AccountingRow yet")
    (is (empty? (filter #(= :raise-conductor-stop (get-in % [:command :command]))
                        (b/decisions opts "ws" s 9)))
        "no stop ask: the person is not asked about the host's limits")
    (let [states {"ws" {:state s :pos 9}}
          retry  (:conductor-retry-at s)
          admits (fn [now] (map (comp :command :command) (remove nil? (#'b/dispatch states now (constantly true)))))]
      (testing "no wake and no admission before the retry time, a person's input included"
        (is (empty? (b/wakes (assoc opts :now (dec retry)) states ["ws"])))
        (is (empty? (b/wakes (assoc opts :now (dec retry))
                             {"ws" {:state (state-after-from s [{:command :post-chat :message "m" :text "hi"}]) :pos 10}}
                             ["ws"])))
        (is (empty? (admits (dec retry))))
        (is (= :conductor-backing-off (refusal* s {:command :admit-job :job "k" :now (dec retry)}))))
      (testing "once it has come, the same Job is admitted to its next Attempt, not a new one woken"
        (is (empty? (b/wakes (assoc opts :now retry) states ["ws"])))
        (is (= [:admit-job] (admits retry)))
        (let [s2 (state-after-from s [{:command :admit-job :job "k" :now retry}])]
          (is (empty? (:inbox s2)) "it hears again what it heard")
          (is (= 4 (count (get-in s2 [:jobs "k" :machine :attempts]))))))
      (testing "the rules' loop is told when to look again"
        (is (= 1001 (b/next-retry-in states (- retry 1000))))
        (is (nil? (b/next-retry-in states retry)))))))

(deftest an-answer-given-while-the-conductor-backs-off-is-heard-by-the-turn-after-the-retried-one
  ;; [blocker-answer-wakes] the retried turn's instructions were fixed when it was first started
  (let [row   (fn [k] {:kind k :at "t" :ext "edn"})
        [s0]  (exhausted-conductor-turns 1 1000000)
        s     (state-after-from s0 [{:command :create-workstream :identity {:project :nido :external-refs [] :created-at "2026-12-25T00:00:00Z"}}
                                    {:command :append-entry :after 0 :row (row :blocker) :content "b"}
                                    {:command :append-entry :after 1 :row (row :blocker-answered) :content "a"}])
        retry (:conductor-retry-at s)
        answers (fn [items] (filter #(= :blocker-answered (:kind %)) items))
        wakes (fn [s now] (b/wakes (assoc opts :now now) {"ws" {:state s :pos 9}} ["ws"]))
        again (state-after-from s [{:command :admit-job :job "k" :now retry}])
        ended (state-after-from again [{:command :record-outcome :job "k" :outcome :completed :now retry}])]
    (is (empty? (wakes s retry)) "its retry wakes no second turn")
    (is (empty? (answers (vals (get-in again [:jobs "k" :hears])))) "the retried turn does not hold the answer")
    (is (= [2] (map :seq (answers (vals (:inbox again))))) "which stays in the inbox while it runs")
    (is (= [2] (map :seq (answers (vals (:inbox ended))))) "and once it has ended")
    (let [[w & more] (wakes ended retry)
          next-turn  (state-after-from ended [(:command w)])]
      (is (and w (nil? more)) "then the conductor is woken")
      (is (= [2] (map :seq (answers (mapcat (comp vals :hears) (vals (:jobs next-turn)))))) "and hears it"))))

(deftest a-backoff-that-ends-while-the-wakes-are-decided-still-admits
  ;; The retry time passes after `wakes` read the clock and before the loop computes its wait: the
  ;; loop must still look again, not block on an empty queue until an unrelated commit.
  (let [[s] (exhausted-conductor-turns 1 (+ (- (System/currentTimeMillis) (d/exhaustion-backoff-ms 1)) 50))
        submitted (atom [])
        orig b/wakes]
    (with-redefs [b/wakes (fn [& args] (let [r (doall (apply orig args))] (Thread/sleep 200) r))]
      (let [buf (b/start {:submit #(swap! submitted conj %) :spec-fn (:spec-fn opts)})]
        (try
          (b/changed! buf [{:ws "ws" :state s :pos 9}])
          (Thread/sleep 800)
          (is (some #(= [:admit-job "k"] ((juxt :command :job) (:command %))) @submitted)
              "the conductor's Job is admitted to its next Attempt once its retry time has come")
          (finally (b/stop! buf)))))))

(deftest the-backoff-doubles-to-a-ceiling
  (is (= [30000 60000 120000 240000 480000 900000 900000]
         (map d/exhaustion-backoff-ms [1 2 3 4 5 6 20]))))

(deftest a-conductor-turn-that-completes-clears-the-backoff
  (let [[s0] (exhausted-conductor-turns 2 5)
        s (state-after-from s0 [{:command :admit-job :job "k" :now (:conductor-retry-at s0)}
                                {:command :record-outcome :job "k" :outcome :completed :now (:conductor-retry-at s0)}])]
    (is (= :completed (get-in s [:jobs "k" :status])) "the Job it kept open ends with its last Attempt")
    (is (= [0 0 nil] ((juxt :conductor-failures :conductor-exhaustions :conductor-retry-at) s)))))

(deftest a-unit-owes-its-session-before-its-first-turn
  ;; The provisioner makes what `sessions-owed` says, keeping its attempts in control: the buffer
  ;; issues no provisioning command of any kind.
  (let [s (state-after [{:command :open-unit :unit "u" :project "p" :goal "g"}])
        provisioning? #(#{:record-provision-outcome :record-provision-attempt} (get-in % [:command :command]))]
    (is (= [{:unit "u" :want :up :project "p" :cwd nil}] (d/sessions-owed s)))
    (is (not-any? provisioning? (b/decisions opts "ws" s 2)) "the buffer leaves it to the provisioner")
    (is (= :session-not-ready (refusal* s {:command :start-job :job "t" :unit "u" :spec spec})))
    (let [s2 (state-after-from s [{:command :record-provision-outcome :unit "u" :attempt "u up 2" :want :up
                                   :outcome :done :cwd "/wt"}])
          [s3 [e]] (d/step s2 {:command :start-job :job "t" :unit "u" :spec (assoc spec :cwd "/elsewhere")})]
      (is (= [{:command :start-job :job "conductor-3" :unit nil :hears ["#1 unit-ready"]}]
             (map #(dissoc (:command %) :spec) (b/decisions opts "ws" s2 3)))
          "only the conductor is owed, woken to direct a unit that has nothing to run")
      (is (= "/wt" (get-in e [:spec :cwd])) "a unit job runs in its session, whatever it was told")
      (testing "a merge owes a stop, and a close a destroy"
        (let [s4 (state-after-from s3 [{:command :record-outcome :job "t" :outcome :completed}
                                       {:command :record-merge :unit "u"}])
              closed (state-after-from s4 [{:command :close-workstream}])]
          (is (= [{:unit "u" :want :stopped :project "p" :cwd "/wt"}] (d/sessions-owed s4)))
          (is (= [{:unit "u" :want :destroyed :project "p" :cwd "/wt"}] (d/sessions-owed closed)))
          (is (not-any? provisioning? (b/decisions opts "ws" closed 9))
              "a destroy is the reaper's to make, once nothing of the workstream runs"))))))

(deftest a-conductor-s-question-without-options-reaches-the-person-as-asked
  (let [asked  [{:command :start-job :job "k" :unit nil :spec spec}
                {:command :record-outcome :job "k" :outcome :asked :call {:id "c" :question "What should the page say?"}}]
        raised (fn [s] (filter #(= :raise-operator-ask (:command (:command %))) (b/decisions opts "ws" s 9)))
        s      (state-after asked)]
    (is (= [{:command :raise-operator-ask :ask "ask k c" :binds ["k"] :concerns nil
             :content {:question "What should the page say?"}}]
           (map :command (raised s))))
    (testing "and the person's words resume its turn"
      (let [s2 (state-after-from s [(:command (first (raised s)))
                                    {:command :answer-operator-ask :ask "ask k c" :answer "Closed today." :by :person}])]
        (is (= {:answered "Closed today."} (get-in s2 [:jobs "k" :resolution])))))
    (testing "one a later conductor turn overtook is not brought up"
      (is (empty? (raised (state-after (conj asked {:command :start-job :job "k2" :unit nil :spec spec}))))))
    (testing "but one a resumed turn asks after a later one started is, as nothing overtook it"
      (let [again (state-after-from s [(:command (first (raised s)))
                                       {:command :start-job :job "k2" :unit nil :spec spec}
                                       {:command :record-outcome :job "k2" :outcome :completed}
                                       {:command :answer-operator-ask :ask "ask k c" :answer "Closed today." :by :person}
                                       {:command :resume-job :job "k"}
                                       {:command :record-outcome :job "k" :attempt 2 :outcome :asked
                                        :call {:id "c2" :question "In which language?"}}])]
        (is (= ["ask k c2"] (map (comp :ask :command) (raised again))))
        (is (empty? (raised (state-after-from again [{:command :start-job :job "k3" :unit nil :spec spec}])))
            "until a turn starts after it")))
    (testing "closed between phases, an overtaken one is raised too: no conductor is woken to ask it again"
      (is (= ["ask k c"] (map (comp :ask :command)
                              (raised (assoc (state-after (conj asked {:command :start-job :job "k2" :unit nil :spec spec}))
                                             :closed? true :closed-as :between-phases))))))
    (testing "nor one on a workstream closed for good or discarded"
      (is (empty? (raised (assoc s :closed? true :closed-as :done))))
      (is (empty? (raised (assoc s :discarded? true)))))
    (testing "a unit's is still its conductor's to dispose of"
      (is (empty? (raised (state-after [{:command :open-unit :unit "u" :project "p" :goal "g" :session-cwd "/w"}
                                        {:command :start-job :job "t" :unit "u" :spec spec}
                                        {:command :record-outcome :job "t" :outcome :asked :call {:id "c" :question "Go?"}}])))))))

(deftest a-question-asked-between-phases-reaches-the-person
  (let [ask    {:question "Is the first phase healthy?" :explored "it landed"
                :options [{:option "Yes" :consequence "The gate may open."} {:option "No" :consequence "It waits."}]}
        closed (fn [outcome]
                 (-> (state-after [{:command :create-workstream :identity {:project :p :created-at "2026-12-22T00:00:00Z"}}
                                   {:command :open-unit :unit "u" :project "p" :goal "g" :session-cwd "/w"}
                                   {:command :start-job :job "k" :unit nil :spec spec}
                                   {:command :start-job :job "t" :unit "u" :spec spec}
                                   {:command :record-merge :unit "u"}
                                   {:command :close-workstream}])
                     (d/evolve {:event :entry-appended :row {:seq 1 :kind :closed}
                                :content (pr-str {:format :closed :outcome outcome})})))
        asks   (fn [s job] (state-after-from s [{:command :record-outcome :job job :outcome :asked :call (assoc ask :id "c")}]))
        raised (fn [s] (keep #(when (= :raise-operator-ask (:command (:command %))) (:command %)) (b/decisions opts "ws" s 9)))]
    (doseq [[job what] [["k" "the conductor's turn"] ["t" "the unit's turn that landed it"]]]
      (testing what
        (let [s  (asks (closed :between-phases) job)
              [r & more] (raised s)
              s2 (state-after-from s [r])]
          (is (= :asked (get-in s [:jobs job :status])))
          (is (and r (nil? more)))
          (is (= ["Is the first phase healthy?"] (map #(get-in % [:content :question]) (d/awaiting-person s2))))
          (is (:asking? (d/summary s2)) "the core answers it as asking")
          (let [s3 (state-after-from s2 [{:command :answer-operator-ask :ask (:ask r) :answer "Yes" :by :person}])]
            (is (some #(= {:command :resume-job :job job} (:command %)) (b/decisions opts "ws" s3 10))
                "and the answer resumes it"))))
      (testing (str what ", asked with no options: raised as it was asked, and answered in words")
        (let [s   (state-after-from (closed :between-phases)
                                    [{:command :record-outcome :job job :outcome :asked
                                      :call {:id "c" :question "Which date did you announce?"}}])
              [r] (raised s)
              s2  (state-after-from s [r])
              s3  (state-after-from s2 [{:command :answer-operator-ask :ask (:ask r) :answer "the 9th" :by :person}])]
          (is (= ["Which date did you announce?"] (map #(get-in % [:content :question]) (d/awaiting-person s2))))
          (is (= {:answered "the 9th"} (get-in s3 [:jobs job :resolution])))))
      (testing (str what ", on a workstream closed for good")
        (let [s (asks (closed :done) job)]
          (is (= :cancelled (get-in s [:jobs job :status])))
          (is (= "Is the first phase healthy?" (get-in s [:jobs job :detail :asked :question])))
          (is (empty? (raised s)))
          (is (not (:asking? (d/summary s)))))))))

(deftest only-an-undone-dismissal-reopens-quietly
  (let [step!  (fn [s c] (let [[s2 _ r] (d/step s c)] (assert (nil? r) (pr-str r c)) s2))
        chat   (fn [id] {:command :post-chat :message id :text id})
        notice (fn [id] {:command :post-notice :notice id :text id})
        entry  (fn [s outcome] (d/evolve s {:event :entry-appended :row {:seq 1 :kind :closed}
                                            :content (pr-str {:format :closed :outcome outcome})}))
        open   (reduce step! d/empty-state
                       [{:command :create-workstream :identity {:project :p :created-at "2026-12-22T00:00:00Z"}}
                        (chat "m1")])
        shut   (step! open {:command :close-workstream :stop? true})
        reopen #(step! % {:command :reopen-workstream})]
    (is (b/wake-owed? open 3))
    (testing "undoing a dismissal wakes nobody, and the next item has the whole inbox heard"
      (let [back  (reopen (entry shut :dismissed))
            again (step! back (notice "n1"))]
        (is (= 1 (count (:inbox back))) "what it had not heard is kept")
        (is (not (b/wake-owed? back 3)))
        (is (b/wake-owed? again 3))
        (is (= 2 (count (:inbox again))))))
    (testing "and so does one whose ledger was dismissed before the core closed"
      (is (not (b/wake-owed? (reopen (step! (entry open :dismissed) {:command :close-workstream})) 3))))
    (testing "what nido put there while it was dismissed wakes nobody either"
      (is (not (b/wake-owed? (reopen (d/evolve (entry shut :dismissed) {:event :notice-posted :notice "n" :text "n"})) 3))))
    (testing "what the person said since the dismissal does"
      (is (b/wake-owed? (reopen (step! (entry shut :dismissed) (chat "m2"))) 3)))
    (testing "any other reopen leaves every item owed a hearing"
      (doseq [outcome [:done :between-phases :dropped]]
        (is (b/wake-owed? (reopen (entry shut outcome)) 3) outcome))
      (is (b/wake-owed? (reopen shut) 3)))
    (testing "an item after the reopen in its own commit is never quieted"
      (is (b/wake-owed? (reduce d/evolve (entry shut :dismissed)
                                [{:event :workstream-reopened} {:event :notice-posted :notice "n" :text "n"}])
                        3)))))

(deftest a-stopped-conductor-asks-the-person-and-their-answer-wakes-it
  (let [s (state-after (concat [{:command :open-unit :unit "u" :project "p" :goal "g" :session-cwd "/w"}
                                {:command :start-job :job "t" :unit "u" :spec spec}
                                {:command :record-outcome :job "t" :outcome :completed}]
                               (mapcat (fn [i] (let [k (str "k" i)]
                                                 [{:command :start-job :job k :unit nil :spec spec :hears :inbox}
                                                  {:command :record-outcome :job k :outcome :failed}]))
                                       (range 3))))
        [stop] (b/decisions opts "ws" s 9)
        s2 (state-after-from s [(:command stop) {:command :post-chat :message "m" :text "hello?"}])]
    (is (= :raise-conductor-stop (get-in stop [:command :command])))
    (is (= 1 (count (d/awaiting-person s2))))
    (is (empty? (b/decisions opts "ws" s2 10)) "a person's input does not pass the stop")
    (let [s3 (state-after-from s2 [{:command :answer-operator-ask :ask (get-in stop [:command :ask]) :answer "wake" :by :person}])]
      (is (= [:start-job] (map (comp :command :command) (b/decisions opts "ws" s3 11)))))))

(deftest background-wakes-are-capped-and-a-person-s-input-is-not
  (let [handed (state-after [{:command :hand-over :summary "x"}])
        chatted (state-after [{:command :post-chat :message "m" :text "hi"}])
        states {"a" {:state handed :pos 1} "b" {:state handed :pos 2} "c" {:state handed :pos 3}
                "p" {:state chatted :pos 4}}
        ws (map :ws (b/wakes (assoc opts :wake-cap 2) states ["a" "b" "c" "p"]))]
    (is (= ["p" "a" "b"] ws))
    (testing "running background jobs count against the cap"
      (let [running (state-after-from handed [{:command :start-job :job "k" :unit nil :spec spec :hears :inbox}
                                              {:command :hand-over :summary "y"}])]
        (is (= ["p"] (map :ws (b/wakes (assoc opts :wake-cap 1) (assoc states "a" {:state running :pos 5}) ["a" "b" "c" "p"]))))))))

(deftest a-triggers-unit-starts-its-first-turn-once-its-session-is-up
  (let [first-turn {:spec {:executor :claude :instructions "/triage-bug BR-1"}}
        s (state-after [{:command :open-unit :unit "u" :project "p" :goal "g" :first-job first-turn}])]
    (is (not-any? #(= :start-job (get-in % [:command :command])) (b/decisions opts "ws" s 1))
        "no session yet: nothing starts")
    (let [s (state-after-from s [{:command :record-provision-outcome :unit "u" :attempt "a" :want :up :outcome :done
                                  :cwd "/w"}])
          starts (filter #(= :start-job (get-in % [:command :command])) (b/decisions opts "ws" s 2))]
      (is (= [{:key "buffer/first/ws/u/2" :ws "ws"
               :command {:command :start-job :job "u first" :unit "u"
                         :spec {:executor :claude :instructions "/triage-bug BR-1"}}}]
             starts))
      (let [s (state-after-from s [(:command (first starts))])]
        (is (= "/w" (get-in s [:jobs "u first" :spec :cwd])) "it runs in the unit's session")
        (is (empty? (d/first-jobs-owed s)) "and is owed once")))))

(deftest a-first-turn-names-the-executor-its-unit-was-opened-with-and-no-other
  ;; [spec-names-no-executor-buffer]
  (doseq [turn-spec [{:instructions "/triage-bug BR-1"} {:executor :codex :instructions "/triage-bug BR-1"}]]
    (let [s (state-after [{:command :open-unit :unit "u" :project "p" :goal "g" :first-job {:spec turn-spec}}
                          {:command :record-provision-outcome :unit "u" :attempt "a" :want :up :outcome :done
                           :cwd "/w"}])]
      (is (= [turn-spec] (keep #(when (= :start-job (get-in % [:command :command])) (get-in % [:command :spec]))
                               (b/decisions (assoc opts :executor :claude) "ws" s 2)))))))

(deftest a-triggers-first-turn-waits-for-the-rebase-its-unit-owes
  ;; [first-turn-waits-for-the-rebase]: a trigger's unit whose project's main moved before its
  ;; first job started does not start that job on the old main.
  (let [first-turn {:spec {:executor :claude :instructions "/triage-bug BR-1"}}
        firsts (fn [s pos] (filter #(= (str "buffer/first/ws/u/" pos) (:key %)) (b/decisions opts "ws" s pos)))
        s (state-after [{:command :create-workstream
                         :identity {:project :nido :external-refs [] :created-at "2026-12-04T00:00:00Z"}}
                        {:command :open-unit :unit "u" :project "p" :goal "g" :first-job first-turn}
                        {:command :note-main-moved :project "p" :commit "c1" :observed-at 10 :holding []}
                        {:command :record-provision-outcome :unit "u" :attempt "a" :want :up :outcome :done :cwd "/w"}])]
    (is (= ["u"] (map :unit (d/rebases-owed s))) "the unit owes a rebase onto the moved main")
    (is (empty? (firsts s 1)) "its session is up, and its first job is held")
    (is (empty? (d/first-jobs-owed s)))
    (testing "the job started as the rebase is not its first job, and the first job still waits while it runs"
      (let [s (state-after-from s [{:command :start-job :job "u rebase" :unit "u" :spec spec :rebase? true}])]
        (is (= "c1" (get-in s [:jobs "u rebase" :spec :rebase-onto])))
        (is (empty? (firsts s 2)))
        (let [s (state-after-from s [{:command :record-outcome :job "u rebase" :outcome :completed}])]
          (is (empty? (firsts s 3)) "the rebase job ended, but the rebase is not recorded yet")
          (testing "released once the rebase is recorded"
            (let [s (state-after-from s [{:command :record-rebase :unit "u" :onto "c1" :at "2026-12-04T01:00:00Z"}])]
              (is (empty? (d/rebases-owed s)))
              (is (= [{:key "buffer/first/ws/u/4" :ws "ws"
                       :command {:command :start-job :job "u first" :unit "u"
                                 :spec {:executor :claude :instructions "/triage-bug BR-1"}}}]
                     (firsts s 4))))))))
    (testing "released too once a failed rebase is recorded against the noted main"
      (let [s (state-after-from s [{:command :record-rebase-failed :unit "u" :onto "c1" :at "t"
                                    :reason "main's checks fail"}])]
        (is (= ["u first"] (map (comp :job :command) (firsts s 5))))))))

(deftest a-conductor-turn-is-given-the-images-the-messages-it-hears-carry
  (let [img (apply str (repeat 64 "b"))
        s   (state-after [{:command :post-chat :message "m1" :text "look" :images [img]}
                          {:command :post-chat :message "m2" :text "and this, again" :images [img]}])
        f   (b/conductor-spec-fn {:socket "/s" :bb-bin "bb" :src "/src" :ws-dir (constantly "/ws")})
        items (sort-by :id (vals (:inbox s)))
        spec (f "ws" "c1" s items)]
    (is (= [img] (:images spec)) "each image once, in order")
    (is (re-find #"with 1 image attached to this prompt, in order: b{64}" (:instructions spec))))
  (testing "a job hearing no images is given none"
    (let [s (state-after [{:command :post-chat :message "m1" :text "hi"}])
          f (b/conductor-spec-fn {:socket "/s" :bb-bin "bb" :src "/src" :ws-dir (constantly "/ws")})]
      (is (not (contains? (f "ws" "c1" s (vals (:inbox s))) :images))))))

(deftest the-conductor-tools-run-from-the-source-the-daemon-loaded
  (let [s    (state-after [{:command :post-chat :message "m1" :text "hi"}])
        spec ((b/conductor-spec-fn {:socket "/s" :bb-bin "bb" :ws-dir (constantly "/ws")})
              "ws" "c1" s (vals (:inbox s)))
        root (-> (clojure.java.io/resource "nido/core/buffer.clj") clojure.java.io/file
                 .getParentFile .getParentFile .getParentFile str)]
    (is (= ["--classpath" root "-m" "nido.core.buffer" "tools" "/s" "ws" "c1"]
           (get-in spec [:mcp-servers "nido-conductor" :args])))))

(deftest the-conductor-is-told-where-the-recipe-stands
  (let [s     (state-after [{:command :create-workstream :identity {:project :brian :external-refs [] :created-at "2026-11-24T00:00:00Z"}}])
        add   (fn [s kind] (first (d/step s {:command :append-entry :after (d/latest-seq s)
                                              :row {:kind kind :at "t" :ext "edn"} :content "{}"})))
        brief #(b/brief "brian/ws" % [])]
    (is (re-find #"Recipe: not running" (brief s)))
    (let [held (reduce add s [:activated :intent])]
      (is (re-find #"design is NOT cleared \(recorded: intent\)" (brief held)))
      (is (re-find #"do not direct a unit to build" (brief held)))
      (is (re-find #"the design is cleared" (brief (reduce add held [:baseline :design :design-cleared])))))))

(deftest past-clearance-the-conductor-is-told-what-the-pipeline-says-is-owed
  (let [s       (state-after [{:command :create-workstream :identity {:project :brian :external-refs [] :created-at "2026-11-24T00:00:00Z"}}])
        add     (fn [s kind] (first (d/step s {:command :append-entry :after (d/latest-seq s)
                                                :row {:kind kind :at "t" :ext "edn"} :content "{}"})))
        held    (reduce add s [:activated :intent :baseline :design])
        cleared (add held :design-cleared)
        owed    (fn [at stage mode] {:at at :stage stage :mode mode :person nil :held-by nil
                                     :project :brian :ws-id "ws-1"})
        brief   #(b/brief "brian/ws-1" cleared [] %)]
    (testing "asked only where the recipe runs and the design is cleared"
      (is (not (#'b/owed-wanted? s)))
      (is (not (#'b/owed-wanted? held)))
      (is (#'b/owed-wanted? cleared)))
    (testing "implement owed: the unit records the layers and the implementation, citing the cleared design"
      (let [t (brief (owed :design-cleared :implement :working-copy))]
        (is (re-find #"Owed now: implement — at design-cleared" t))
        (is (re-find #":layer-completed" t))
        (is (re-find #":implementation-completed citing the design the :design-cleared names" t))
        (is (re-find #"nido:workstream:entry:add :project brian :ws-id ws-1" t))))
    (testing "held by a run: it watches for the release rather than looking again later"
      (let [t (brief (assoc (owed :implemented :review-implementation :mechanical) :held-by "impl-1"))]
        (is (re-find #"A run holds the workstream \(impl-1\)" t))
        (is (re-find #"set a watch \{kind: review-claim-free\} and end your job" t))
        (is (not (re-find #"look again once" t)))))
    (testing "implemented: the implementation review is owed, run by the unit"
      (let [t (brief (owed :implemented :review-implementation :mechanical))]
        (is (re-find #"Owed now: the implementation review — at implemented" t))
        (is (re-find #"nido:review:loop" t))
        (is (not (re-find #"Owed now: implement —" t)))))
    (testing "the review's direction calls no converged review a candidate by itself"
      (let [t (brief (owed :implemented :review-implementation :mechanical))]
        (is (re-find #"a release candidate if its QA passes or does not apply" t))
        (is (not (re-find #"converges the workstream is a release candidate\." t)))))
    (testing "QA owed or failed: the unit walks, plans or fixes, and nothing directs a landing"
      (let [walk (brief (owed :qa-owed :walk-qa :authoring))
            plan (brief (owed :qa-unplanned :plan-qa :authoring))
            fix  (brief (owed :qa-failed :address-qa :working-copy))]
        (is (re-find #"Owed now: the QA walk — at qa-owed" walk))
        (is (re-find #"agent-browser" walk))
        (is (re-find #"nido:workstream:screenshot:add" walk))
        (is (re-find #"Owed now: the QA plan — at qa-unplanned" plan))
        (is (re-find #":kind :qa-plan" plan))
        (is (re-find #"~/Code/nido/docs/reference/qa-brief\.md" plan))
        (is (re-find #"Every step, and everything its Before you start asks for, must be something the walk can do in the session's own running web app" plan))
        (is (re-find #"no step or precondition may need the Student App: a check that would is left out of the plan" plan))
        (is (re-find #"Naming a visual the web app draws after the Student App is not needing it" plan))
        (is (re-find #"A step that needs the Student App is not walked and recorded :blocked: the unit first records a newer :qa-plan citing the same design without that step, and walks that plan" walk))
        (testing "the planner declares the roles and their state, every step names one"
          (is (re-find #":roles \(\{:id :kind :needs\}" plan))
          (is (re-find #":steps \(\{:id :role :action :expected :claims\}" plan))
          (is (re-find #":claims the ids of the design's claims the step exercises" plan))
          (is (re-find #"Declare every role the plan's steps are performed as, with the state each needs, and give every step its role" plan))
          (is (re-find #"name roles as the project's docs/reference/qa-roles\.md \(in its worktree\) does, where the project has one" plan)))
        (testing "the walker casts every role before walking, and asks rather than stand an account in"
          (is (re-find #"Before walking, it casts every role the plan declares" walk))
          (is (re-find #"in the session's own app and database that is in the role's declared state" walk))
          (is (re-find #"accounts and setup helpers the project's docs/reference/qa-roles\.md \(in its worktree\) names" walk))
          (is (re-find #"When a role cannot be cast with an account in its declared state, it records no walk and asks the person, naming the role and the state it needs" walk))
          (is (re-find #"it never plays a role with another account, and never walks a step as an account other than the one cast for its role" walk))
          (is (re-find #"with its :cast — one \{:role :account\} for every role" walk)))
        (is (re-find #"Owed now: what the QA walk found — at qa-failed" fix))
        (doseq [t [walk plan fix]
                :let [line (re-find #"Owed now: [^\n]*" t)]]
          (is (re-find #"no release candidate" line))
          (is (not (re-find #"is a release candidate|lands it with Land" line))))))
    (testing "the standing rule makes a candidate only once QA passes or does not apply"
      (is (re-find #"converges and its QA passes or does not apply, a workstream becomes a release candidate"
                   (brief nil))))
    (testing "a release candidate owes a unit nothing"
      (is (re-find #"Owed: nothing — at release-candidate" (brief (owed :release-candidate :land :release)))))
    (testing "a person's stage is not directed to a unit"
      (is (re-find #"it is the person's to do"
                   (brief (assoc (owed :blocked :answer-blocker :human) :person :answer-blocker)))))
    (testing "unread, the brief still names the order the recipe owes"
      (is (re-find #"could not be read now.*implement.*nido:review:loop" (brief nil))))))

(deftest the-spec-asks-what-is-owed-only-past-clearance
  (let [s       (state-after [{:command :create-workstream :identity {:project :brian :external-refs [] :created-at "2026-11-24T00:00:00Z"}}])
        add     (fn [s kind] (first (d/step s {:command :append-entry :after (d/latest-seq s)
                                                :row {:kind kind :at "t" :ext "edn"} :content "{}"})))
        asked   (atom [])
        f       (b/conductor-spec-fn {:socket "/s" :bb-bin "bb" :ws-dir (constantly "/ws")
                                      :owed (fn [ws] (swap! asked conj ws)
                                              {:at :implemented :stage :review-implementation :mode :mechanical
                                               :project :brian :ws-id "ws-1"})})]
    (f "brian/ws-1" "c1" (reduce add s [:activated :intent]) [])
    (is (= [] @asked) "not while the design is uncleared")
    (let [spec (f "brian/ws-1" "c2" (reduce add s [:activated :intent :baseline :design :design-cleared]) [])]
      (is (= ["brian/ws-1"] @asked))
      (is (re-find #"the implementation review" (:instructions spec))))))

(deftest the-conductor-hears-what-the-person-answered
  (let [s  (state-after [{:command :start-job :job "k" :unit nil :spec spec}
                         {:command :record-outcome :job "k" :outcome :asked
                          :call {:id "c" :question "open unit b?" :explored "x" :options [{:option "yes" :consequence "That is what happens."} {:option "no" :consequence "That is what happens."}] :recommendation "yes"}}])
        [raise] (b/decisions opts "ws" s 3)
        answer "1. open unit b? — yes\n   The person's comment on question 1: only after a's tests pass"
        s2 (state-after-from s [(:command raise)
                                {:command :answer-operator-ask :ask "ask k c" :answer answer :by :person}])
        item (some #(when (= :ask-answered (:kind %)) %) (vals (:inbox s2)))]
    (testing "the inbox item carries the answer value as given"
      (is (= answer (:answer item))))
    (testing "the brief prints it beside the ask's id, every line under the item"
      (let [t (b/brief "ws" s2 [item])]
        (is (str/includes? t "the person answered operator ask ask k c, answering:\n    1. open unit b? — yes\n       The person's comment on question 1: only after a's tests pass"))))
    (testing "a withdrawal carries no answer"
      (let [s3 (state-after-from s [(:command raise)
                                    {:command :withdraw-operator-ask :ask "ask k c" :reason "no" :by :person}])
            w  (some #(when (= :ask-answered (:kind %)) %) (vals (:inbox s3)))]
        (is (= :withdrawn (:how w)))
        (is (not (contains? w :answer)))
        (is (re-find #"(?m)the person withdrawn operator ask ask k c$" (b/brief "ws" s3 [w])))))))

(deftest askers-are-told-a-comment-may-push-back
  (doseq [[where text] [["ask briefing" (ask-tool/briefing)]
                        ["conductor brief" (b/brief "ws" d/empty-state [])]]
          ;; Where the markdown wraps a line says nothing about what it says.
          :let [text (str/replace text #"\s+" " ")]]
    (testing where
      (is (str/includes? text "comment on a question") "an answer may carry a per-question comment")
      (is (str/includes? text "with or without an option chosen"))
      (is (str/includes? text "re-asking or reframing") "a disputing comment is answered by a re-ask or reframe")
      (is (str/includes? text "never by proceeding on an option nobody chose")))))

;; ── a drain's conductor ──────────────────────────────────────────────────────

(defn- drain-state
  "A drain's state: its ledger index holds a :drain birth entry, and its inbox a notice."
  []
  (-> (state-after [{:command :post-notice :notice "wake:charter:1" :text "Drain chartered: propose one."}])
      (assoc :ledger [{:seq 1 :kind :drain}])))

(def ^:private coord-brief "You coordinate drain ws-d of brian.\nYour levers, each run as printed:\n- bb --config \"${NIDO_HOME:-$HOME/.nido}/core/current/bb.edn\" nido:drain:propose")

(deftest a-drain-s-conductor-is-told-its-coordinator-brief-and-the-asking-rules
  (let [asked (atom [])
        f     (b/conductor-spec-fn {:socket "/s" :bb-bin "bb" :ws-dir (constantly "/ws")
                                    :drain-brief (fn [ws] (swap! asked conj ws) coord-brief)})
        s     (drain-state)
        i     (:instructions (f "brian/ws-d" "conductor-1" s (vals (:inbox s))))]
    (is (= ["brian/ws-d"] @asked))
    (is (str/starts-with? i coord-brief) "the coordinator brief, as the verb printed it, comes first")
    (is (str/includes? i "mcp__nido__ask as the ONLY tool call"))
    (is (str/includes? i (ask-tool/briefing)) "the ask briefing")
    (is (str/includes? i "Answer every chat message the person sent with reply_chat"))
    (is (str/includes? i "notice wake:charter:1") "what it has not yet heard")
    (is (not (str/includes? i "Act ONLY through the nido conductor tools")) "not the generic role")
    (is (not (str/includes? i "You are the conductor of nido workstream")))
    (doseq [unit-rule ["answer_call" "start_unit_job" "settle_unknown" "Never ask the person whether to land"]]
      (is (not (str/includes? i unit-rule)) (str "no generic Rule for conducting units: " unit-rule)))))

(deftest every-conductor-is-told-how-to-settle-a-unit-s-unknown
  (let [f       (b/conductor-spec-fn {:socket "/s" :bb-bin "bb" :ws-dir (constantly "/ws")
                                      :drain-brief (constantly coord-brief)})
        unknown #(assoc-in % [:units "u"] {:id "u" :status :open :project "brian" :goal "g"
                                           :session {:status :ready :cwd "/wt/u"}
                                           :unknowns #{"attempt/j/1"}})
        told    #(:instructions (f "brian/ws" "conductor-1" % (vals (:inbox %))))
        plain   (state-after [{:command :hand-over :summary "x"}])]
    (doseq [[who s] {"a drain's" (drain-state) "any other" plain}]
      (testing who
        (let [i (told (unknown s))]
          (is (str/includes? i "UNKNOWN, to settle: \"attempt/j/1\"; its worktree is /wt/u"))
          (is (str/includes? i "until you settle it (settle_unknown, under its key) by observing what happened"))
          (is (str/includes? i "by an ask of your own (mcp__nido__ask), only when an effect outside the worktree may have happened")))
        (is (not (str/includes? (told s) "settle_unknown")) "nothing to settle, nothing said")))))

(deftest any-other-conductor-is-briefed-as-before-and-the-reader-is-not-asked
  (let [asked (atom 0)
        f     (b/conductor-spec-fn {:socket "/s" :bb-bin "bb" :ws-dir (constantly "/ws")
                                    :drain-brief (fn [_] (swap! asked inc) coord-brief)})
        g     (b/conductor-spec-fn {:socket "/s" :bb-bin "bb" :ws-dir (constantly "/ws")})
        s     (state-after [{:command :hand-over :summary "x"}])
        items (vals (:inbox s))]
    (is (= (f "brian/ws" "c" s items) (g "brian/ws" "c" s items)))
    (is (= (b/brief "brian/ws" s items) (:instructions (f "brian/ws" "c" s items))))
    (is (zero? @asked))))

(deftest a-drain-wake-is-withheld-while-no-brief-is-given
  (let [f (b/conductor-spec-fn {:socket "/s" :bb-bin "bb" :ws-dir (constantly "/ws") :drain-brief (constantly nil)})
        o {:spec-fn f :max-failures 3}
        s (drain-state)]
    (is (nil? (f "brian/ws-d" "c" s (vals (:inbox s)))) "no spec without the brief")
    (is (empty? (b/decisions o "brian/ws-d" s 3)) "no command under the wake's key")
    (is (every? :withheld? (b/wakes o {"brian/ws-d" {:state s :pos 3}} ["brian/ws-d"])))
    (testing "the wake is decided again within the retry interval, and sent once a brief is given"
      (let [given     (atom false)
            submitted (atom [])
            buf (b/start {:submit #(swap! submitted conj %) :withheld-retry-ms 50
                          :spec-fn (b/conductor-spec-fn {:socket "/s" :bb-bin "bb" :ws-dir (constantly "/ws")
                                                         :drain-brief (fn [_] (when @given coord-brief))})})]
        (try
          (b/changed! buf [{:ws "brian/ws-d" :state s :pos 3}])
          (Thread/sleep 200)
          (is (empty? @submitted) "nothing sent while withheld")
          (reset! given true)
          (Thread/sleep 400)
          (is (= ["buffer/wake/conductor-3"] (distinct (map :key @submitted))))
          (finally (b/stop! buf)))))))

(deftest a-brief-that-cannot-be-read-says-why-once
  ;; Reported from clutch brian: a drain's coordinator went unwoken for fifty minutes while its
  ;; brief failed, and nothing said so.
  (let [answer (atom nil)
        read!  (b/drain-brief-reader {:bb-bin "bb" :nido-dir "/n" :timeout-ms 5})
        ask    (fn [r]
                 (reset! answer r)
                 (let [err (java.io.StringWriter.)]
                   [(binding [*err* err] (read! "brian/ws-d")) (str err)]))]
    (with-redefs [nido.platform.launch/call! (fn [_ _] @answer)]
      (let [[b said] (ask {:exit 1 :out "" :err "brief: no such plan\n"})]
        (is (nil? b))
        (is (re-find #"brian/ws-d is not woken .*exited 1: brief: no such plan" said)))
      (is (= [nil ""] (ask {:exit 1 :out "" :err "brief: no such plan\n"})) "the same reason once")
      (is (re-find #"did not end within 5 ms" (second (ask {:timed-out true}))) "a new reason is said")
      (is (= ["the brief" ""] (ask {:exit 0 :out "the brief\n" :err ""})))
      (is (re-find #"did not end" (second (ask {:timed-out true}))) "and said again after a brief was read"))))

(deftest a-notice-wakes-under-the-background-cap
  (let [noticed (state-after [{:command :post-notice :notice "n" :text "census"}])]
    (is (not (b/person-input? noticed)))
    (is (= ["a"] (map :ws (b/wakes (assoc opts :wake-cap 1)
                                   {"a" {:state noticed :pos 1} "b" {:state noticed :pos 2}} ["a" "b"]))))))

(deftest a-withheld-wake-takes-no-place-under-the-background-cap
  (let [noticed (state-after [{:command :post-notice :notice "n" :text "census"}])
        f       (b/conductor-spec-fn {:socket "/s" :bb-bin "bb" :ws-dir (constantly "/ws") :drain-brief (constantly nil)})
        ws      (b/wakes (assoc opts :wake-cap 1 :spec-fn f)
                         {"d" {:state (drain-state) :pos 1} "b" {:state noticed :pos 2}} ["d" "b"])]
    (is (= ["d"] (map :ws (filter :withheld? ws))) "the drain is withheld")
    (is (= ["b"] (map :ws (remove :withheld? ws))) "and its place passes to the next workstream owed")))

(deftest a-blocker-answer-and-a-wake-wake-the-conductor-and-say-what-they-are
  (let [id {:project :nido :external-refs [] :created-at "2026-11-27T00:00:00Z"}
        row (fn [k] {:kind k :at "t" :ext "edn"})
        s (state-after [{:command :create-workstream :identity id}
                        {:command :append-entry :after 0 :row (row :blocker) :content "b"}
                        {:command :append-entry :after 1 :row (row :blocker-answered) :content "a"}])
        woken (state-after [{:command :create-workstream :identity id}
                            {:command :wake-conductor :by :person}])]
    (doseq [st [s woken]]
      (is (= [:start-job] (map (comp :command :command) (b/decisions opts "ws" st 3)))
          "the conductor is woken")
      (is (b/person-input? st) "as by a person's input, which no cap holds back"))
    (testing "the brief says each in plain words, never as its raw kind"
      (let [t (b/brief "ws" s (vals (:inbox s)))]
        (is (re-find #"the person answered a blocker: their answer is the workstream's ledger entry at seq 2" t))
        (is (not (re-find #"- :blocker-answered" t))))
      (let [t (b/brief "ws" woken (vals (:inbox woken)))]
        (is (re-find #"the person woke this workstream" t))
        (is (not (re-find #"- :woken" t)))))))

(deftest a-conductor-turn-names-an-executor-only-when-one-was-configured
  (let [s (state-after [{:command :post-chat :message "m1" :text "hi"}])]
    (is (not (contains? ((b/conductor-spec-fn {:socket "/s" :bb-bin "bb" :ws-dir (constantly "/ws")})
                         "ws" "c1" s (vals (:inbox s)))
                        :executor))
        "none configured: the runner's default runs it")
    (is (= :other (:executor ((b/conductor-spec-fn {:executor :other :socket "/s" :bb-bin "bb" :ws-dir (constantly "/ws")})
                              "ws" "c1" s (vals (:inbox s))))))))

(deftest start-unit-turn-writes-the-executor-only-when-the-conductor-names-one
  (let [cmd (:command (get @#'b/tools "start_unit_job"))]
    (is (not (contains? (:spec (cmd {:unit "u" :instructions "go"})) :executor)))
    (is (= :codex (get-in (cmd {:unit "u" :instructions "go" :executor "codex"}) [:spec :executor])))))

(deftest a-landing-granted-directive-names-who-gave-the-grant
  ;; [autonomous-pass-grants-cleared-landings]: nido's grant's directive names nido as its giver.
  (let [said #(b/brief "brian/ws" {:units {}} [{:kind :landing-granted :by %}])]
    (is (str/includes? (said "nido") "nido granted the landing"))
    (is (not (str/includes? (said "nido") "the person pressed Land")))
    (is (str/includes? (said "person") "the person pressed Land"))))

;; Slices of brian's drain spent one of nido's three landing requests on a landing refused for want
;; of a pull request (2026-12-23).
(deftest a-landing-of-an-opened-pull-request-pushes-in-the-same-job
  ;; [an-opened-pr-is-pushed-in-the-landing-job]
  (let [state   (fn [landing kinds] {:units {} :grants {:merge {:by "nido" :occurrence 1}}
                                     :binding {:qa :none :landing landing :by "nido"}
                                     :ledger (vec (map-indexed (fn [i k] {:seq (inc i) :kind k}) kinds))})
        granted (fn [landing & kinds] (b/brief "brian/ws" (state landing kinds) [{:kind :landing-granted :by "nido"}]))
        owed    (fn [landing at & kinds]
                  (b/brief "brian/ws" (state landing (into [:activated :intent :design :design-cleared] kinds)) []
                           {:at at :stage :land :mode :working-copy :project "brian" :ws-id "ws"}))
        pushes? #(and (str/includes? % "in that same job, before it runs pr:land")
                      (str/includes? % "Never push to a PR in the merge queue"))]
    (doseq [l [:pr-auto :pr-squash]]
      (is (pushes? (granted l :review :pr-opened)))
      (is (not (pushes? (granted l :review))) "one still to open is pushed by opening it")
      (is (pushes? (owed l :land-granted :review :pr-opened)))
      (is (pushes? (owed l :slice-landing :review :pr-opened))))
    (is (not (pushes? (granted :push-main :review :pr-opened))))
    (is (not (pushes? (owed :push-main :land-granted :review :pr-opened))))
    (testing "and so does the direction that clears a refused landing"
      (let [t (b/brief "brian/ws" (state :pr-auto [:activated :intent :design :design-cleared :pr-opened :landing]) []
                       {:at :landing-refused :stage :clear-refusal :mode :working-copy
                        :refusal {:seq 3 :words "w" :in-a-row 1 :row [{:seq 3 :words "w"}]}})]
        (is (re-find #"push it, never while the PR is in the merge queue" t))
        (is (re-find #"pr:land` again in that working copy, in the same job" t))))))

(deftest a-refused-landing-that-waits-on-an-acceptance-goes-to-the-person
  (let [t (b/brief "nido/ws" {:units {} :grants {:merge {:by "person" :occurrence 1}}
                              :binding {:qa :none :landing :push-main :by "nido"}
                              :ledger (vec (map-indexed (fn [i k] {:seq (inc i) :kind k})
                                                        [:activated :intent :design :design-cleared :review :landing]))}
                   [] {:at :landing-refused :stage :clear-refusal :mode :working-copy
                       :refusal {:seq 6 :words "assumed  — One writer runs at a time." :in-a-row 1
                                 :row [{:seq 6 :words "assumed  — One writer runs at a time."}]}})]
    (is (str/includes? t "or when the refusal names an assumption the person has not accepted"))
    (is (str/includes? t "quotes what the assumption says, not its id alone"))
    (is (str/includes? t "an option to accept it, saying the landing is then made again"))
    (is (str/includes? t "one to reject it, saying the design is then changed so it no longer rests on it and is reviewed again"))
    (is (str/includes? t "records an acceptance only on their word"))
    (is (str/includes? t "One writer runs at a time."))))

(deftest a-slice-s-landing-under-way-directs-the-pull-request-it-owes-first
  ;; The slice's own landing position, which no direction for a release candidate covers.
  (let [said   (fn [landing & kinds]
                 (b/brief "brian/ws" {:units {} :grants {:merge {:by "nido" :occurrence 1}}
                                      :binding {:qa :none :landing landing :by "nido"}
                                      :ledger (vec (map-indexed (fn [i k] {:seq (inc i) :kind k})
                                                                (into [:slice :activated :design :design-cleared :review] kinds)))}
                          [] {:at :slice-landing :stage :land :mode :working-copy :project :brian :ws-id "ws"}))
        opens? #(str/includes? % "open it with /prepare-draft-pr first")
        pushes? #(str/includes? % "before it runs pr:land: compare the PR's head")]
    (doseq [l [:pr-auto :pr-squash]]
      (is (= [true false] ((juxt opens? pushes?) (said l))) (str l " with no PR recorded"))
      (is (= [false true] ((juxt opens? pushes?) (said l :pr-opened))) (str l " with one recorded")))
    (is (str/includes? (said :push-main) "Owed now: the landing granted on this slice"))
    (is (= [false false] ((juxt opens? pushes?) (said :push-main))) "a project that pushes main owes none")))

(deftest a-granted-landing-directs-the-pull-request-it-owes-first
  (let [said (fn [landing & kinds]
               (b/brief "brian/ws" (cond-> {:units {} :ledger (vec (map-indexed (fn [i k] {:seq (inc i) :kind k}) kinds))}
                                     landing (assoc :binding {:qa :none :landing landing :by "nido"}))
                        [{:kind :landing-granted :by "nido"}]
                        {:at :slice-landing :stage :land :mode :working-copy :project :brian :ws-id "ws"}))
        opens? #(str/includes? % "open it with /prepare-draft-pr first")]
    (doseq [l [:pr-auto :pr-squash]]
      (is (opens? (said l :slice :review)) (str l " with no PR recorded"))
      (is (not (opens? (said l :slice :review :pr-opened))) (str l " with one recorded")))
    (is (not (str/includes? (said :push-main :slice :review) "/prepare-draft-pr"))
        "[no-pr-step-without-a-pr-landing-brief-and-procedure]")
    (is (not (opens? (said nil :slice :review))) "nothing says how it lands")
    (testing "and says it again in every later brief that directs the landing"
      (let [later (fn [owed & kinds]
                    (b/brief "brian/ws" {:units {} :grants {:merge {:by "nido" :occurrence 1}}
                                         :binding {:qa :none :landing :pr-auto :by "nido"}
                                         :ledger (vec (map-indexed (fn [i k] {:seq (inc i) :kind k})
                                                                   (into [:activated :design :design-cleared :review] kinds)))}
                             [{:kind :job-ended :unit "u1" :job "u1-a" :outcome :failed}] owed))]
        (doseq [owed [{:at :published :stage :review-implementation :mode :mechanical :project :brian :ws-id "ws"}
                      {:at :landing-refused :stage :clear-refusal :mode :working-copy :project :brian :ws-id "ws"
                       :refusal {:words "no pull request" :in-a-row 1 :row []}}]]
          (is (opens? (later owed)) (str (:at owed) " with no PR recorded"))
          (is (not (opens? (later owed :pr-opened))) (str (:at owed) " with one recorded")))))))

;; Four granted landings sat for a day (2026-12-19): the grant was told once, its landing was cut off,
;; and every later brief said the person lands it with Land, which the board no longer offered.
(deftest a-held-land-is-directed-in-every-brief-until-it-merges
  (let [state {:units  {}
               :ledger [{:seq 1 :kind :activated} {:seq 2 :kind :design} {:seq 3 :kind :design-cleared} {:seq 4 :kind :review}]}
        held  (assoc state :grants {:merge {:by "person" :occurrence 1}})
        ended [{:kind :job-ended :unit "u1" :job "u1-a" :outcome :failed}]]
    (doseq [owed [{:at :release-candidate :stage :land :mode :release :project :nido :ws-id "ws-1"}
                  {:at :published :stage :review-implementation :mode :mechanical :project :nido :ws-id "ws-1"}]]
      (testing (str (:at owed) " under a held Land, hearing only that a job ended")
        (let [b (b/brief "nido/ws-1" held ended owed)]
          (is (str/includes? b (if (= :published (:at owed))
                                 "Owed now: the implementation review, then the landing the person granted with Land"
                                 "Owed now: the landing the person granted with Land")))
          (is (= (= :published (:at owed)) (str/includes? b "nido:review:loop` first")))
          (is (str/includes? b "nido:workstream:pr:land"))
          (is (not (str/includes? b "the person lands it with Land")))
          (is (not (str/includes? b "Direct no unit to do it")))))
      (testing (str (:at owed) " with no Land held directs no landing")
        (is (not (str/includes? (b/brief "nido/ws-1" state ended owed) "nido:workstream:pr:land")))))
    (testing "a Land held directs no landing where something else is owed first"
      (is (not (str/includes? (b/brief "nido/ws-1" held ended {:at :qa-owed :stage :walk-qa :mode :working-copy
                                                              :project :nido :ws-id "ws-1"})
                              "nido:workstream:pr:land"))))))

(deftest every-conductor-is-told-a-design-run-s-question-is-the-loop-s
  (let [rule  #"A design review run's question reaches the person only on the blocker that run appends when it stops\. An ask a unit raises over a design run's question is returned with return_call naming that blocker's entry, never answered by you and never raised to the person\."
        s     (state-after [{:command :create-workstream :identity {:project :brian :external-refs [] :created-at "2026-11-24T00:00:00Z"}}])
        f     (b/conductor-spec-fn {:socket "/s" :bb-bin "bb" :ws-dir (constantly "/ws")
                                    :drain-brief (constantly coord-brief)})
        d     (drain-state)]
    (testing "the generic brief"
      (is (re-find rule (b/brief "brian/ws" s []))))
    (testing "a drain's brief, as conductor-spec-fn composes it"
      (is (re-find rule (:instructions (f "brian/ws-d" "conductor-1" d (vals (:inbox d)))))))))

;; ── watches ──────────────────────────────────────────────────────────────────

(def ^:private t0 1000000)

(defn- step [s c] (let [[s2 _ r] (d/step s c)] (assert (nil? r) (pr-str r c)) s2))

(def ^:private unit-ws
  (state-after [{:command :create-workstream :identity {:project :p :created-at "2026-12-05"}}
                {:command :open-unit :unit "u" :project "p" :goal "g" :session-cwd "/w"}]))

(deftest a-released-review-claim-wakes-the-conductor-that-watched-it
  (let [held  (step unit-ws {:command :take-review-claim :loop "r" :kind :diff-review :target nil :now t0 :lease-ms 60000})
        s     (step held {:command :set-watch :on {:kind :review-claim-free} :why "the review lets go"
                          :by :conductor :now t0})
        heard (count (:inbox s))]
    (is (empty? (#'b/fires-due {"p/ws" {:state s :pos 4}} (+ t0 10))) "nothing while the claim holds")
    (let [released (step s {:command :release-review-claim :loop "r"})
          [f & more] (#'b/fires-due {"p/ws" {:state released :pos 5}} (+ t0 10))]
      (is (nil? more))
      (is (= "buffer/watch/p/ws/w1/fired/5" (:key f)))
      (let [fired (step released (assoc (:command f) :now (+ t0 11)))
            items (vals (:inbox fired))]
        (is (= (inc heard) (count items)))
        (is (some #(and (= :watch-fired (:kind %)) (= "the review lets go" (:why %))) items))
        (testing "and the conductor is woken for it, under the cap, with no person's Wake"
          (is (b/wake-owed? fired 3))
          (is (not (b/person-input? fired))))
        (testing "the brief says why in words, never the raw kind"
          (let [text (b/brief "p/ws" fired (sort-by :id items))]
            (is (str/includes? text "the review lets go"))
            (is (not (str/includes? text ":watch-fired")))))))
    (testing "a lease that ends fires nothing by itself; the claim's lapse, a commit, fires it"
      (is (empty? (#'b/fires-due {"p/ws" {:state s :pos 4}} (+ t0 120000))))
      (is (not= 60001 (#'b/next-watch-in {"p/ws" {:state s :pos 4}} t0)) "nor is its end a moment to look again")
      (let [lapsed (step s {:command :lapse-review-claim :loop "r" :until (+ t0 60000)
                            :lease {:loop "r" :until (+ t0 60000)} :now (+ t0 120000)})
            [f] (#'b/fires-due {"p/ws" {:state lapsed :pos 5}} (+ t0 120000))]
        (is (= "buffer/watch/p/ws/w1/fired/5" (:key f)))))))

(deftest a-retried-session-coming-up-wakes-the-conductor
  (let [failed (-> unit-ws
                   (step {:command :record-session-lost :unit "u"})
                   (step {:command :record-provision-outcome :unit "u" :attempt "a1" :want :up :outcome :failed :detail "x"}))
        retried (step failed {:command :retry-provision :unit "u" :now t0})]
    (is (empty? (#'b/fires-due {"p/ws" {:state retried :pos 9}} (+ t0 1))))
    (let [up (-> retried
                 (step {:command :record-provision-outcome :unit "u" :attempt "a2" :want :up :outcome :done :cwd "/w"}))
          [f] (#'b/fires-due {"p/ws" {:state up :pos 11}} (+ t0 2))
          fired (step up (assoc (:command f) :now (+ t0 2)))]
      (is (= :fire-watch (get-in f [:command :command])))
      (is (empty? (:watches fired)))
      (is (= 1 (count (filter #(= :watch-fired (:kind %)) (vals (:inbox fired))))) "heard once")
      (is (b/wake-owed? fired 3)))))

(deftest what-held-only-within-a-batch-fires-nothing-and-loses-no-wait
  ;; [buffer-fires-core-watches] the writer hands over a workstream's state after its last commit of
  ;; a batch, so what came and went inside one is never looked at
  (let [take    {:command :take-review-claim :loop "r" :kind :diff-review :target nil :now t0 :lease-ms 60000}
        let-go  {:command :release-review-claim :loop "r"}
        up      {:command :record-provision-outcome :unit "u" :attempt "a2" :want :up :outcome :done :cwd "/w"}
        lost    {:command :record-session-lost :unit "u"}
        failed  {:command :record-provision-outcome :unit "u" :attempt "a1" :want :up :outcome :failed :detail "x"}
        watched (fn [s on] (step s {:command :set-watch :on on :why "w" :by :conductor :now t0}))
        due     (fn [s pos now] (#'b/fires-due {"p/ws" {:state s :pos pos}} now))]
    (doseq [[what s on came went]
            [["a review claim let go and taken by the next run" (step unit-ws take) {:kind :review-claim-free}
              let-go (assoc take :loop "r2")]
             ["a session up and lost again" (-> unit-ws (step lost) (step failed))
              {:kind :session :unit "u" :status :ready} up lost]]]
      (testing what
        (let [s       (watched s on)
              between (step s came)
              after   (step between went)]
          (is (= 1 (count (due between 5 (+ t0 10)))) "it held in between")
          (is (= :watch-does-not-hold
                 (:reason (nth (d/step after (assoc (:command (first (due between 5 (+ t0 10)))) :now (+ t0 10))) 2)))
              "a fire over what is gone would be refused: nobody is woken to act on it")
          (is (empty? (due after 6 (+ t0 10))))
          (is (= 1 (count (:watches after))) "the wait stands")
          (is (= [:lapsed] (map #(get-in % [:command :how]) (due after 6 (+ t0 d/default-lapse-ms)))) "and never past its lapse"))))
    (testing "the next time it holds, it fires"
      (let [s (-> (step unit-ws take) (watched {:kind :review-claim-free})
                  (step let-go) (step (assoc take :loop "r2")) (step (assoc let-go :loop "r2")))]
        (is (= [:fired] (map #(get-in % [:command :how]) (due s 7 (+ t0 10)))))))
    (testing "a moment, once passed, holds at every later look"
      (let [s (watched unit-ws {:kind :time :at (+ t0 5)})]
        (is (= [:fired :fired] (map #(get-in (first (due s 7 %)) [:command :how]) [(+ t0 5) (+ t0 5000)])))))))

(deftest the-running-rules-read-watches-only-at-a-batch-s-end
  ;; [buffer-fires-core-watches] another stream's commit after the condition held, and before it
  ;; went, is still inside the batch
  (let [now     (System/currentTimeMillis)
        take    {:command :take-review-claim :loop "r" :kind :diff-review :target nil :now now :lease-ms 60000}
        let-go  {:command :release-review-claim :loop "r"}
        watched (-> (step unit-ws take)
                    (step {:command :set-watch :on {:kind :review-claim-free} :why "w" :by :conductor :now now}))
        free    (step watched let-go)
        taken   (step free (assoc take :loop "r2"))
        sent    (atom [])
        buf     (b/start (assoc opts :submit #(swap! sent conj %)))
        fires   #(filterv (fn [e] (= :fire-watch (get-in e [:command :command]))) @sent)]
    (try
      (b/changed! buf [{:ws "p/ws" :state free :pos 5 :superseded? true :followed? true}
                       {:ws "p/other" :state unit-ws :pos 6 :followed? true}
                       {:ws "p/ws" :state taken :pos 7}])
      (b/changed! buf [{:ws "p/ws" :state (step taken (assoc let-go :loop "r2")) :pos 8}])
      (let [end (+ (System/currentTimeMillis) 5000)]
        (while (and (empty? (fires)) (< (System/currentTimeMillis) end)) (Thread/sleep 20)))
      (is (= ["buffer/watch/p/ws/w1/fired/8"] (mapv :key (fires)))
          "nothing for the claim free within the first batch, one fire once a batch leaves it free")
      (finally (b/stop! buf)))))

(deftest a-watch-on-another-workstream-is-decided-over-its-state-and-attested
  (let [s (step unit-ws {:command :set-watch :on {:kind :entry :entry-kind :design-cleared :after 2 :ws "p/other"}
                         :why "the other design clears" :by :conductor :now t0})
        other (assoc d/empty-state :ledger [{:seq 3 :kind :design-cleared}])
        [f] (#'b/fires-due {"p/ws" {:state s :pos 4} "p/other" {:state other :pos 77}} (+ t0 1))]
    (is (= "buffer/watch/p/ws/w1/fired/4/p/other@77" (:key f)))
    (is (= {:command :fire-watch :watch "w1" :how :fired :observer :core
            :observed {:ws "p/other" :pos 77 :saw {:entry 3 :entry-kind :design-cleared}}}
           (:command f)))
    (testing "and its lapse is keyed by where that workstream stood, though its condition did not hold there"
      (let [lapse (fn [pos] (map :key (#'b/fires-due {"p/ws" {:state s :pos 4} "p/other" {:state d/empty-state :pos pos}}
                                                     (+ t0 d/default-lapse-ms))))]
        (is (= [(str "buffer/watch/p/ws/w1/lapsed/4/p/other@77/" (+ t0 d/default-lapse-ms))] (lapse 77)))
        (is (not= (lapse 77) (lapse 78)))))
    (testing "a watch on another workstream still lapses"
      (let [[f] (#'b/fires-due {"p/ws" {:state s :pos 4}} (+ t0 d/default-lapse-ms))]
        (is (= :lapsed (get-in f [:command :how])))))))

(deftest a-watch-on-a-workstream-the-rules-were-not-handed-is-decided-over-its-committed-state
  ;; [every-watch-lapses] a start hands the rules no closed workstream nothing is owed for, so a watch
  ;; naming one would lapse there although what it waits for holds
  (let [now    (System/currentTimeMillis)
        on     {:kind :entry :entry-kind :design-cleared :after 2 :ws "p/closed"}
        watched (step unit-ws {:command :set-watch :on on :why "the other design clears" :by :conductor :now now :lapse-ms 1})
        closed {:state (assoc d/empty-state :closed? true :ledger [{:seq 3 :kind :design-cleared}]) :pos 77}
        run    (fn [read-ws batches done?]
                 (let [sent (atom []) reads (atom [])
                       buf  (b/start (assoc opts :submit #(swap! sent conj %)
                                            :read-ws (fn [ws] (swap! reads conj ws) (read-ws ws))))
                       fires (fn [] (filterv #(= :fire-watch (get-in % [:command :command])) @sent))]
                   (try
                     (doseq [batch batches] (b/changed! buf batch))
                     (let [end (+ (System/currentTimeMillis) 5000)]
                       (while (and (not (done? (fires))) (< (System/currentTimeMillis) end)) (Thread/sleep 20)))
                     {:fires (fires) :reads @reads}
                     (finally (b/stop! buf)))))]
    (Thread/sleep 5)
    (testing "past its lapse too, it ends as fired, saying what was read and where"
      (let [{:keys [fires reads]} (run {"p/closed" closed} [[{:ws "p/ws" :state watched :pos 4}]] seq)]
        (is (= {:command :fire-watch :watch "w1" :how :fired :observer :core
                :observed {:ws "p/closed" :pos 77 :saw {:entry 3 :entry-kind :design-cleared}}}
               (:command (first fires))))
        (is (= ["p/closed"] (distinct reads)))))
    (testing "what a commit says of it since stands over what was read"
      (let [{:keys [fires]} (run {"p/closed" {:state d/empty-state :pos 70}}
                                 [[{:ws "p/ws" :state (assoc-in watched [:watches "w1" :lapses-at] (+ now 60000)) :pos 4}]
                                  [{:ws "p/closed" :state (:state closed) :pos 77}]]
                                 seq)]
        (is (= [[:fired 77]] (map (juxt #(get-in % [:command :how]) #(get-in % [:command :observed :pos])) fires)))))
    (testing "one no store holds is waited for until the lapse"
      (is (= [:lapsed] (distinct (map #(get-in % [:command :how])
                                      (:fires (run {} [[{:ws "p/ws" :state watched :pos 4}]] seq)))))))))

(deftest a-read-that-fails-holds-back-no-other-watch
  (let [now   (System/currentTimeMillis)
        lapsing (fn [on] (step unit-ws {:command :set-watch :on on :why "w" :by :conductor :now now :lapse-ms 1}))
        sent  (atom []) reads (atom 0)
        buf   (b/start (assoc opts :submit #(swap! sent conj %)
                              :read-ws (fn [_] (swap! reads inc) (throw (ex-info "unreadable" {})))))
        ended (fn [] (into {} (for [{:keys [ws command]} @sent :when (= :fire-watch (:command command))] [ws (:how command)])))
        batch (fn [pos] [{:ws "p/names" :pos pos
                          :state (lapsing {:kind :entry :entry-kind :design-cleared :after 2 :ws "p/closed"})}
                         {:ws "p/other" :pos pos :state (lapsing {:kind :entry :entry-kind :design-cleared :after 2})}])
        until (fn [f] (let [end (+ (System/currentTimeMillis) 5000)]
                        (while (and (not (f)) (< (System/currentTimeMillis) end)) (Thread/sleep 20))))]
    (Thread/sleep 5)
    (try
      (b/changed! buf (batch 4))
      (until #(= 2 (count (ended))))
      (is (= {"p/names" :lapsed "p/other" :lapsed} (ended)) "neither outlives its lapse")
      (let [n @reads]
        (b/changed! buf (batch 5))
        (until #(< n @reads))
        (is (< n @reads) "a failed read is no answer kept: the next pass reads again"))
      (finally (b/stop! buf)))))

(deftest a-workstream-is-read-only-for-an-open-watch-that-names-it-and-once
  (let [now     (System/currentTimeMillis)
        set-on  (fn [on] (step unit-ws {:command :set-watch :on on :why "w" :by :conductor :now now}))
        naming  (set-on {:kind :entry :entry-kind :design-cleared :after 2 :ws "p/closed"})
        own     (set-on {:kind :entry :entry-kind :design-cleared :after 2})
        stands  {:state (assoc d/empty-state :closed? true) :pos 77}
        ;; each batch is a pass of its own: the next is handed over once the last one's was made
        reads   (fn [read-ws batches]
                  (let [reads (atom []) passes (atom 0)
                        buf   (b/start (assoc opts :submit (constantly nil)
                                              :read-ws (fn [ws] (swap! reads conj ws) (read-ws ws))
                                              :machine {:hold! (constantly true)
                                                        :sync! (fn [_] (swap! passes inc))}))]
                    (try
                      (doseq [[n batch] (map-indexed vector batches)]
                        (b/changed! buf batch)
                        (let [end (+ (System/currentTimeMillis) 5000)]
                          (while (and (<= @passes n) (< (System/currentTimeMillis) end)) (Thread/sleep 5))))
                      (is (<= (count batches) @passes) "every batch had its pass")
                      @reads
                      (finally (b/stop! buf)))))
        passes  (fn [state] (mapv (fn [pos] [{:ws "p/ws" :state state :pos pos}]) [4 5 6]))]
    (testing "no watch, or one on its own workstream, reads nothing"
      (is (= [] (reads {"p/closed" stands} (passes unit-ws))))
      (is (= [] (reads {"p/closed" stands} (passes own)))))
    (testing "one naming a workstream the rules hold reads nothing"
      (is (= [] (reads {} (into [[(assoc stands :ws "p/closed") {:ws "p/ws" :state naming :pos 4}]] (passes naming))))))
    (testing "one a closed workstream left reads nothing"
      (is (= [] (reads {"p/closed" stands} (passes (assoc naming :closed? true))))))
    (testing "one naming a workstream they were not handed reads it once, however many passes follow"
      (is (= ["p/closed"] (reads {"p/closed" stands} (passes naming)))))
    (testing "and once too where no commit made it"
      (is (= ["p/closed"] (reads {} (passes naming)))))))

;; ── the owed rebase onto a moved main [conductor-directs-the-rebase] [rebase-turn-contract] ──

(defn- rebasing-ws
  "A recorded workstream with unit u1 in project p, its session ready, p's main noted at c1, and the
   core's rebase onto it conflicted, so an agent owes it."
  [& more]
  (state-after (concat [{:command :create-workstream :identity {:project :nido :external-refs [] :created-at "2026-12-04T00:00:00Z"}}
                        {:command :open-unit :unit "u1" :project "p" :goal "g" :session-cwd "/w"}
                        {:command :note-main-moved :project "p" :commit "c1" :observed-at 10 :holding []}
                        {:command :start-job :job "u1 rebase" :unit "u1" :now 11
                         :spec {:executor :command :job-type :core-rebase :argv ["step"] :cwd "/w" :rebase-onto "c1"}}
                        {:command :record-outcome :job "u1 rebase" :outcome :completed :now 12
                         :output {:outcome :conflicted :onto "c1" :paths ["a.clj"]}}]
                       more)))

(deftest a-unit-owing-a-rebase-is-directed-to-it-as-its-next-turn
  (let [t (b/brief "nido/ws" (rebasing-ws) [])]
    (is (re-find #"Rebase:" t))
    (is (re-find #"unit u1 owes a rebase onto c1, p's new main\. It conflicts in a\.clj\. Start its next job as that rebase now, before any other direction to that unit" t))
    (is (re-find #"start_unit_job with rebase: true" t))
    (is (re-find #"never ask them whether to rebase" t))
    (testing "the job's instructions carry the whole contract"
      (doseq [re [#"nido:workstream:rebase`" #"Resolve every conflict yourself" #"Check only that each file whose conflict you resolved still loads or compiles; run nothing else"
                  #":record true" #":abandon true :reason" #"not tried onto this commit again"
                  #"only when you can name, by id, the intent's done-when condition or the design claim"]]
        (is (re-find re t) (str re))))
    (is (not (re-find #"nido:test|project's checks" t)) "no check of the project is asked for")
    (testing "the handed-over item says what it is and points at the rebase"
      (let [s (rebasing-ws)
            t (b/brief "nido/ws" s (vals (:inbox s)))]
        (is (re-find #"nido could not bring unit u1 onto c1.*conflicts in a\.clj.*said under Rebase below" t))))))

(deftest a-rebase-the-core-owes-directs-nobody
  (let [t (b/brief "nido/ws" (rebasing-ws {:command :note-main-moved :project "p" :commit "c2" :observed-at 20 :holding []}) [])]
    (is (not (re-find #"Rebase:|owes a rebase" t)))))

(deftest a-refused-landing-directs-no-rebase-the-core-owes
  ;; [core-owed-rebase-directs-nobody]: clearing the refusal is directed without the rebase
  (let [newer   {:command :note-main-moved :project "p" :commit "c2" :observed-at 20 :holding []}
        other   {:command :open-unit :unit "u2" :project "q" :goal "g" :session-cwd "/w2"}
        refused {:at :landing-refused :stage :clear-refusal :mode :working-copy
                 :refusal {:words "main moved" :in-a-row 1 :row [{:words "main moved"}]}}
        said    (fn [& more]
                  (let [s (assoc (apply rebasing-ws more) :grants {:merge {:by "person" :occurrence 1}})]
                    [(d/rebases-owed s) (b/brief "nido/ws" s [] refused)]))
        rebases #"jj rebase|fetch and rebase|rebase its branch"
        nidos   #"nido itself brings unit u1 onto the moved main: never direct a rebase there"]
    (testing "the only open unit is the core's to rebase"
      (let [[owed t] (said newer)]
        (is (= [["u1" :core]] (map (juxt :unit :by) owed)))
        (is (not (re-find rebases t)))
        (is (re-find nidos t))
        (is (re-find #"entry_kind: rebased, after: \d+" t) "a rebase the core makes wakes nobody, so it is watched")
        (is (re-find #"nido:workstream:pr:land` again" t) "the refusal is still cleared and landed again")))
    (testing "beside a unit whose rebase is not the core's, only the core's is excepted"
      (let [[_ t] (said newer other)]
        (is (re-find rebases t))
        (is (re-find nidos t))))
    (testing "with none the core's, nothing is excepted"
      (let [[_ t] (said)]
        (is (re-find rebases t))
        (is (not (re-find #"nido itself brings" t)))))))

(deftest a-unit-whose-turn-is-active-is-left-to-finish-it
  (doseq [[label more] [["running" [{:command :start-job :job "t1" :unit "u1" :spec spec}]]
                        ["asked"   [{:command :start-job :job "t1" :unit "u1" :spec spec}
                                    {:command :record-outcome :job "t1" :outcome :asked
                                     :call {:id "c" :question "Go?" :explored "x"
                                            :options [{:option "A" :consequence "x"}]}}]]]]
    (let [t (b/brief "nido/ws" (apply rebasing-ws more) [])]
      (is (re-find #"A job of it is \w+ \(t1\): direct nothing to that unit now and wait to hear that job end" t) label)
      (is (not (re-find #"start_unit_job with rebase: true" t)) label))))

(deftest a-unit-left-to-finish-its-turn-is-directed-nothing-anywhere-in-the-brief
  ;; [rebase-waits-for-the-units-turn]: the granted landing and what the recipe owes wait too.
  (let [add     (fn [s kind] (first (d/step s {:command :append-entry :after (d/latest-seq s)
                                               :row {:kind kind :at "t" :ext "edn"} :content "{}"})))
        cleared (fn [& more] (assoc (reduce add (apply rebasing-ws more) [:activated :design :design-cleared])
                                    :grants {:merge {:by "person" :occurrence 1}}))
        busy    {:command :start-job :job "t1" :unit "u1" :spec spec}
        other   {:command :open-unit :unit "u2" :project "q" :goal "g" :session-cwd "/w2"}
        items   [{:kind :landing-granted :by "person"} {:kind :unit-ready :unit "u1"}]
        owed    [{:at :design-cleared :stage :implement :mode :working-copy}
                 {:at :implemented :stage :review-implementation :mode :mechanical}
                 {:at :release-candidate :stage :land :mode :release}
                 {:at :landing-refused :stage :clear-refusal :mode :working-copy
                  :refusal {:words "red" :in-a-row 1 :row [{:words "red"}]}}]
        directs #"(?i)direct it now|direct the unit|direct, without asking|start its work with"
        excepts #"None of this is directed to unit u1 now"]
    (doseq [o owed]
      (testing (str (:stage o))
        (let [t (b/brief "nido/ws" (cleared busy) items o)]
          (is (not (re-find directs t)))
          (is (re-find #"Owed now: .*" t) "what is owed is still named")
          (is (re-find #"not to be directed now: unit u1 has a job active" t)))
        (testing "with another unit open, every directing line excepts the unit left alone"
          (let [t (b/brief "nido/ws" (cleared busy other) items o)]
            (is (some #(re-find directs %) (str/split-lines t)))
            (doseq [line (str/split-lines t) :when (re-find directs line)]
              (is (re-find excepts line) line))))
        (testing "with no job active, the directions stand unqualified"
          (let [t (b/brief "nido/ws" (cleared) items o)]
            (is (re-find directs t))
            (is (not (re-find excepts t)))))))
    (testing "with no Land held, the review a refused landing owes waits for that unit too"
      (let [refused {:at :landing-refused :stage :review-implementation :mode :mechanical
                     :refusal {:words "red" :in-a-row 1 :row [{:words "red"}] :review-passed? false}}
            told    (fn [& more] (b/brief "nido/ws" (dissoc (apply cleared more) :grants) [] refused))
            review  #"Direct the unit holding the change to run `[^`]*nido:review:loop`"]
        (is (re-find review (told)))
        (is (not (re-find review (told busy))))
        (is (re-find #"not to be directed now: unit u1 has a job active" (told busy)))
        (is (re-find review (told busy other)))
        (is (re-find excepts (told busy other)))
        (doseq [t [(told) (told busy) (told busy other)]]
          (is (re-find #"Direct no landing" t))
          (is (not (re-find #"nido:workstream:pr:land" t))))))
    (testing "unread, or with the design not cleared, the recipe's lines except it too"
      (doseq [s [(cleared busy) (reduce add (rebasing-ws busy) [:activated])]
              line (str/split-lines (b/brief "nido/ws" s []))
              :when (re-find #"direct each unit|Direct units through|Start a unit's next job" line)]
        (is (re-find excepts line) line)))))

(deftest no-rebase-is-said-of-a-unit-that-owes-none
  (let [t (b/brief "nido/ws" (rebasing-ws {:command :note-main-moved :project "p" :commit "c2"
                                            :observed-at 20 :holding ["u1"]}) [])]
    (is (not (re-find #"Rebase:" t)))
    (is (not (re-find #"owes a rebase" t)))))

(deftest a-held-or-refused-workstream-still-directs-the-rebase
  (let [add (fn [s kind] (first (d/step s {:command :append-entry :after (d/latest-seq s)
                                           :row {:kind kind :at "t" :ext "edn"} :content "{}"})))
        held (reduce add (rebasing-ws) [:activated :design])
        refused {:at :landing-refused :stage :landing-refused :mode :human :person :landing-refused
                 :refusal {:words "main moved" :in-a-row 3 :row [{:words "main moved"}]}}]
    (testing "held: the read-only line excepts the owed rebase, and the rebase is directed"
      (let [t (b/brief "nido/ws" held [])]
        (is (re-find #"save the declaration dirs its session names and a unit's owed rebase onto a moved main" t))
        (is (re-find #"start_unit_job with rebase: true" t))))
    (testing "held under a refused landing: the no-rebase line excepts the owed main rebase"
      (let [t (b/brief "nido/ws" held [] refused)]
        (is (re-find #"direct no unit to rebase, resolve or land it until then.*save a unit's rebase onto a moved main" t))
        (is (re-find #"start_unit_job with rebase: true" t))))
    (testing "the person's move at a refused landing: every direct-no-unit line excepts it"
      (let [cleared (reduce add (rebasing-ws) [:activated :design :design-cleared])
            t       (b/brief "nido/ws" cleared [] refused)]
        (is (re-find #"Direct no unit, save a unit's rebase onto a moved main said under Rebase" t))
        (is (re-find #"start_unit_job with rebase: true" t))
        (doseq [line (str/split-lines t)
                :when (re-find #"(?i)direct no unit" line)]
          (is (re-find #"rebase onto a moved main" line) line))))))

(deftest start-unit-turn-marks-the-rebase-only-when-asked
  (let [cmd (:command (get @#'b/tools "start_unit_job"))]
    (is (true? (:rebase? (cmd {:unit "u1" :instructions "i" :rebase true}))))
    (is (false? (:rebase? (cmd {:unit "u1" :instructions "i"}))))))

(deftest each-position-owing-address-findings-is-told-its-own-record
  ;; :findings-open and :review-owed share the stage, but what settles each is a different record
  (let [told (fn [at] (#'b/owed-direction {:at at :stage :address-findings :mode :working-copy
                                           :project :nido :ws-id "ws-1"} false false false nil))
        findings (told :findings-open)
        review   (told :review-owed)]
    (is (str/includes? findings ":findings-resolved") "open findings are settled by recording their resolution")
    (is (not (str/includes? findings "missing claim")) "and are never told the review's gaps")
    (is (str/includes? review "nido:review:loop") "a review that owes the agent is settled, then run again")
    (is (str/includes? review "missing claim"))
    (is (not (str/includes? review ":findings-resolved")))))

(deftest a-retried-session-coming-up-wakes-no-one-beside-its-watch
  ;; [retry-sets-watch] the pass that sees the session up submits its watch's firing and then
  ;; decides the wakes over the state before it: nothing there says the session came up, so no
  ;; wake hears it but the one the firing owes
  (let [up      (state-after [{:command :open-unit :unit "u" :project "p" :goal "g"}
                              {:command :record-provision-outcome :unit "u" :attempt "a1" :want :up :outcome :failed :detail "x"}
                              {:command :retry-provision :unit "u" :now 1}
                              {:command :record-provision-outcome :unit "u" :attempt "a2" :want :up :outcome :done :cwd "/w"}])
        ;; the failure was heard before the retry
        heard   (update up :inbox (partial into {} (remove (comp #{:session-failed} :kind val))))
        pass    (fn [state]
                  (let [sent (atom []) fired (promise)
                        buf (b/start (assoc opts :submit (fn [e] (swap! sent conj (get-in e [:command :command]))
                                                           (when (= :fire-watch (get-in e [:command :command])) (deliver fired true)))))]
                    (try (b/changed! buf [{:ws "x" :state state :pos 1}])
                         (is (deref fired 5000 false) "the watch fires on that pass")
                         (Thread/sleep 200)
                         (distinct @sent)
                         (finally (b/stop! buf)))))]
    (is (= [:fire-watch] (pass heard)))
    (testing "other news the inbox held is heard in a wake of its own"
      (is (= [:fire-watch :start-job]
             (pass (assoc-in heard [:inbox "#9 chat"] {:id "#9 chat" :kind :chat :text "hi" :message "m"})))))))

(deftest wakes-are-issued-in-the-order-they-became-owed-across-the-batches-of-a-pass
  ;; [handover-wakes-are-capped] z became owed a commit before a, so under a cap of one z is
  ;; woken, though both reach the rules in one pass and a sorts first by name
  (let [handed  (state-after [{:command :hand-over :summary "x"}])
        entered (promise) gate (promise) sent (atom [])
        submit  (fn [e]
                  (when (= "x" (:ws e)) (deliver entered true) (deref gate 5000 nil))
                  (swap! sent conj e))
        buf     (b/start (assoc opts :submit submit :wake-cap 1))]
    (try
      (b/changed! buf [{:ws "x" :state handed :pos 1}])
      (is (deref entered 5000 false) "x's wake is being issued")
      ;; both land while the pass that woke x still runs, so the next pass reads them together
      (b/changed! buf [{:ws "x" :state d/empty-state :pos 2} {:ws "z" :state handed :pos 1}])
      (b/changed! buf [{:ws "a" :state handed :pos 1}])
      (deliver gate true)
      (let [end (+ (System/currentTimeMillis) 5000)]
        (while (and (not-any? #(#{"z" "a"} (:ws %)) @sent) (< (System/currentTimeMillis) end))
          (Thread/sleep 20)))
      (Thread/sleep 100)
      (is (= ["z"] (distinct (keep #(#{"z" "a"} (:ws %)) @sent))))
      (finally (b/stop! buf)))))

(defn- slice-brief
  "The brief of a slice's conductor under a held merge grant, hearing `items`, placed as `owed`."
  [state items owed]
  (b/brief "brian/ws" (merge {:units {} :grants {:merge {:by "person" :occurrence 1}}
                              :binding {:qa :none :landing :push-main :by "nido"}
                              :ledger [{:seq 1 :kind :slice}]}
                             state)
           items (when owed (merge {:project :brian :ws-id "ws"} owed))))

(deftest a-slice-hears-its-grant-and-lands-only-at-its-landing
  ;; [a-slices-conductor-is-told-its-recipe]
  (let [granted [{:kind :landing-granted :by "person"}]
        now?    #(str/includes? % "Direct it now, without asking anything")]
    (is (now? (slice-brief {} granted {:at :slice-landing :stage :land :mode :working-copy})))
    (doseq [owed [{:at :qa-owed :stage :walk-qa :mode :authoring}
                  {:at :qa-unplanned :stage :plan-qa :mode :authoring}
                  {:at :qa-failed :stage :address-qa :mode :working-copy}
                  {:at :findings-open :stage :address-findings :mode :working-copy}
                  {:at :blocked :stage :answer-blocker :mode :human :person :person}
                  {:at :slice-cleared :stage :land :mode :human :person :person}
                  nil]
            :let [t (slice-brief {} granted owed)]]
      (is (not (now? t)) (str (:at owed)))
      (is (str/includes? t "the grant stands, but the slice is not placed at its landing now") (str (:at owed))))))

(def ^:private asked
  {"a1" {:id "a1" :status :open :binds #{"conductor-1"} :content {:question "Which one?"}}})

(deftest a-slice-with-a-question-open-is-not-told-to-land
  ;; [a-slices-conductor-is-told-its-recipe] the question is the core's alone: the position names none
  (let [owed    {:at :slice-landing :stage :land :mode :working-copy}
        granted [{:kind :landing-granted :by "nido"}]
        lands?  #(str/includes? % "nido:workstream:pr:land")]
    (doseq [items [[] granted]
            state [{} {:queued-landing {:unit "u" :step :needs-work}}]
            :let [t (slice-brief (assoc state :operator-asks asked) items owed)]]
      (is (not (lands? t)))
      (is (str/includes? t "Owed now: the person's answer to the question open on this workstream, then its landing")))
    (is (str/includes? (slice-brief {:operator-asks asked} granted owed) "but a question on it waits for the person's answer"))
    (testing "an answered one, and one nido raised of itself, hold nothing"
      (doseq [ask [{:status :answered} {:kind :conductor-stopped}]]
        (is (lands? (slice-brief {:operator-asks (update asked "a1" merge ask)} granted owed)))))))

(deftest a-queued-change-over-a-settled-ticket-is-told-what-holds-it
  ;; [a-landing-held-over-a-settled-ticket-is-told] [queued-change-directed-to-no-landing]
  (let [ledger (vec (map-indexed (fn [i k] {:seq (inc i) :kind k}) [:activated :intent :design :design-cleared :review]))
        told   (fn [step state beneath]
                 (b/brief "nido/ws" (merge {:units {} :grants {:merge {:by "person" :occurrence 1}} :ledger ledger
                                            :queued-landing {:unit "u" :step step}} state)
                          [{:kind :landing-granted :by "person"}]
                          {:at :shipped :activated? true :project :nido :ws-id "ws" :beneath beneath}))]
    (doseq [step [:waiting :preparing :ready :landing :asks-person]]
      (doseq [[at stage] [[:qa-failed :address-qa] [:findings-open :address-findings] [:published :review-implementation]]
              :let [t (told step {} {:at at :stage stage :mode :working-copy})]]
        (testing (str step " " at)
          (is (str/includes? t (str "Owed now: " (name stage) " — at " (name at) "; then its landing, under the grant")))
          (is (not (str/includes? t "Owed: nothing")))
          (is (not (str/includes? t "nido:workstream:pr:land")))
          (is (str/includes? t "settled in Notion"))))
      (let [ready {:at :release-candidate :stage :land :mode :release}]
        (is (not (str/includes? (told step {} ready) "Owed: nothing")))
        (is (str/includes? (told step {:operator-asks asked} ready) "Owed now: the person's answer"))))))

;; [conductor-told-the-review-owed] [queued-change-directed-to-no-landing]
(deftest a-queued-change-whose-review-owes-is-told-what-settles-it
  (let [owed   {:at :review-owed :stage :address-findings :mode :working-copy :project :nido :ws-id "ws"}
        ledger (vec (map-indexed (fn [i k] {:seq (inc i) :kind k}) [:activated :intent :design :design-cleared :review]))]
    (doseq [step [:waiting :preparing :ready :landing :asks-person]
            [state settled other] [[{:ledger ledger} "add each missing claim to the design" "nido:drain:misfit"]
                                   [{} "nido:drain:misfit" "add each missing claim to the design"]]
            :let [t (slice-brief (assoc state :queued-landing {:unit "u" :step step}) [] owed)]]
      (testing (str step " " settled)
        (is (str/includes? t "Have no unit repair it before then"))
        (is (str/includes? t "Once it is handed back, direct the unit holding the change to settle what its :review names"))
        (is (str/includes? t settled))
        (is (not (str/includes? t other)))
        (is (str/includes? t "nido:review:loop` again"))
        (is (str/includes? t "Direct no landing before that review passes"))
        (is (not (str/includes? t ":findings-resolved")))
        (is (not (str/includes? t "nido:workstream:pr:land")))))))

(deftest a-land-heard-over-a-settled-ticket-waits-for-what-is-owed-first
  ;; [a-landing-held-over-a-settled-ticket-is-told]
  (let [told (fn [state beneath]
               (b/brief "nido/ws" (merge {:units {} :grants {:merge {:by "person" :occurrence 1}}
                                          :ledger (vec (map-indexed (fn [i k] {:seq (inc i) :kind k})
                                                                    [:activated :intent :design :design-cleared :review]))} state)
                        [{:kind :landing-granted :by "person"}]
                        {:at :shipped :activated? true :project :nido :ws-id "ws" :beneath beneath}))
        now? #(str/includes? % "Direct it now, without asking anything")
        ready {:at :release-candidate :stage :land :mode :release}
        refused {:at :landing-refused :stage :clear-refusal :mode :working-copy :refusal {:words "w" :in-a-row 1}}]
    (is (now? (told {} ready)))
    (is (not (now? (told {} {:at :qa-failed :stage :address-qa :mode :working-copy}))))
    (is (not (now? (told {} {:at :published :stage :review-implementation :mode :mechanical}))))
    (let [t (told {:operator-asks asked} ready)]
      (is (not (now? t)))
      (is (str/includes? t "then the landing the person granted with Land"))
      (is (not (str/includes? t "nido:workstream:pr:land"))))
    (is (str/includes? (told {:operator-asks asked} refused) "start that job only once you hear the answer"))
    (is (not (str/includes? (told {} refused) "start that job only once")))))

(deftest a-slice-whose-granted-landing-failed-is-told-to-clear-it
  ;; [a-slices-failed-landing-is-cleared-under-its-grant]
  (doseq [at [:slice-cleared :slice-reviewed]
          :let [owed {:at at :stage :land :mode :human :person :person}]]
    (is (str/includes? (slice-brief {} [] owed) "direct the unit to clear that, and no landing") (str at))
    (is (not (str/includes? (slice-brief {:grants {}} [] owed) "A landing of it failed")) "no grant, so no failed landing under one"))
  (testing "one the landing queue sent back stands at its landing still"
    (let [owed  {:at :slice-landing :stage :land :mode :working-copy}
          told? #(str/includes? (slice-brief % [] owed) "direct the unit to clear that first")]
      (is (told? {:queued-landing {:unit "u1" :step :needs-work}}))
      (is (not (told? {}))))))

(deftest a-slice-is-told-of-its-batch-and-never-of-a-design
  (doseq [at [:slice-started :implementing]
          :let [t (slice-brief {} [] {:at at :stage :implement :mode :working-copy})]]
    (is (str/includes? t "Owed now: the batch its brief names"))
    (is (not (str/includes? t "the cleared design says"))))
  (is (str/includes? (slice-brief {} [] {:at :qa-owed :stage :walk-qa :mode :authoring}) "citing the same batch without that step")))

(deftest a-slice-someone-activated-is-still-told-its-drains-recipe
  ;; [a-slices-conductor-is-told-its-recipe] an activation stops no recipe: the pipeline places the
  ;; slice by its drain's, so its brief says the same
  (let [ledger  (fn [& kinds] {:ledger (vec (map-indexed (fn [i k] {:seq (inc i) :kind k}) kinds))})
        granted [{:kind :landing-granted :by "person"}]
        now?    #(str/includes? % "Direct it now, without asking anything")]
    (doseq [l [(ledger :slice :activated) (ledger :slice :activated :deactivated :activated)]]
      (is (#'b/owed-wanted? l) "what it owes is asked of the pipeline")
      (doseq [[at stage mode said] [[:slice-started :implement :working-copy "the batch its brief names"]
                                    [:qa-unplanned :plan-qa :authoring "a slice's plan cites its batch and no design"]
                                    [:qa-owed :walk-qa :authoring "citing the same batch without that step"]
                                    [:review-owed :address-findings :working-copy "nido:drain:misfit"]
                                    [:findings-open :address-findings :working-copy ":findings-resolved"]]
              :let [t (slice-brief l granted {:at at :stage stage :mode mode})]]
        (is (str/includes? t said) (str at))
        (is (not (str/includes? t "the design is NOT cleared")) (str at))
        (is (not (now? t)) (str at)))
      (let [t (slice-brief l granted {:at :slice-landing :stage :land :mode :working-copy})]
        (is (now? t))
        (is (str/includes? t "the landing granted on this slice")))
      (testing "the core still holds its code, and the brief never says otherwise"
        (is (some? (d/code-held l)))
        (is (not (str/includes? (slice-brief l [] nil) "unit jobs may change code"))))
      (testing "a refused landing is not left waiting on a design it never owes"
        (is (not (str/includes? (slice-brief l [] {:at :landing-refused :stage :clear-refusal :mode :working-copy
                                                   :refusal {:words "red" :in-a-row 1 :row [{:words "red"}]}})
                                "only once the design clears")))))
    (testing "a recipe someone stopped is not told as running"
      (is (str/includes? (slice-brief (ledger :slice :activated :deactivated) [] nil) "Recipe: not running")))))

(deftest a-slices-qa-plan-is-asked-for-no-claim-the-ledger-refuses
  ;; [qa-step-claims-asked]
  (let [t (slice-brief {} [] {:at :qa-unplanned :stage :plan-qa :mode :authoring})]
    (is (str/includes? t ":claims the ids of the design's claims the step exercises"))
    (is (str/includes? t "a slice's plan cites its batch and no design"))
    (is (not (str/includes? t "batch's instances")))))

(deftest a-slice-whose-landing-failed-waits-for-the-turn-before-its-rebase
  ;; [rebase-waits-for-the-units-turn]
  (let [t (with-redefs [d/rebases-owed (constantly [{:unit "u1" :by :agent :project "brian" :onto "abc"}])]
            (slice-brief {:units {"u1" {:id "u1" :status :open :project "brian" :goal "g"}}
                          :jobs  {"u1-a" {:id "u1-a" :unit "u1" :status :running}}}
                         [] {:at :slice-cleared :stage :land :mode :human :person :person}))]
    (is (str/includes? t "A landing of it failed under the grant still held"))
    (is (str/includes? t "It is not to be directed now"))
    (is (not (str/includes? t "direct the unit to clear that")))))
