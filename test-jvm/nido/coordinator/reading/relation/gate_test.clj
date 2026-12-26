(ns nido.coordinator.reading.relation.gate-test
  "What needs the person of each project, the landing queue's order and what winds down, as the relations
   keep them, against the readings asked over the states whole."
  (:require
   [clojure.test :refer [deftest is testing]]
   [nido.core.domain :as d]
   [nido.test.relations :as r]))

(def ^:private streams ["p/a" "p/b" "q/a"])
(def ^:private triggers ["nightly" "weekly"])

(defn- a-trigger-set [rng]
  (vec (for [t triggers :when (pos? (r/pick rng (range 4)))]
         (cond-> {:name t :enabled? true} (pos? (r/pick rng (range 4))) (assoc :schedule {:at "03:00"})))))

(defn- run-command [rng]
  (let [p (r/pick rng ["p" "q"]) n (r/pick rng (range 6)) id (str "r" n) k (str "work:" p "/" id)]
    (case (int (r/pick rng (range 5)))
      0 [d/triggers-stream {:command :record-triggers :triggers {p (a-trigger-set rng)}}]
      (1 2) [k {:command :start-unit-of-work
                :unit-of-work {:id id :project p :goal "g" :trigger (r/pick rng triggers)
                               :fired-at (str "2026-01-0" (inc (mod (* 5 n) 7)) "T00:00:00Z") :payload {:subject (str "c" n)}}
                :spec {:executor :fake :instructions "i"}}]
      3 [k (r/pick rng [{:command :start-job :job "j" :unit id :spec {:executor :fake :instructions "i"}}
                        {:command :record-provision-outcome :unit id :attempt "p1" :want :up
                         :outcome (r/pick rng [:done :failed]) :cwd "/w" :detail {:message "m"}}])]
      4 [k {:command :record-outcome :job "j" :attempt 1 :outcome (r/pick rng [:completed :failed])}])))

(deftest a-trigger-is-red-while-its-newest-finished-run-failed
  (let [seen (atom 0) known (atom #{})]
    (doseq [seed (range 1 7)]
      (r/call-in-world
       (fn [w]
         (r/a-walk w seed 200 (fn [rng _] (run-command rng))
                   (fn [i] (swap! seen + (count (r/rows w :red-schedule)))
                     (swap! known conj (count (r/rows w :triggers)))
                     (is (= [] (r/differences w [:red-schedule :red-unknown])) (str "seed " seed " at " i)))))))
    (is (pos? @seen))
    (is (= #{0 1 2} @known) "what is not known of either project, of one and of none")))

(defn- session-command [rng]
  (let [p (r/pick rng ["p" "q"]) id (r/pick rng ["s1" "s2"]) k (str "session:" p "/" id)]
    [k (case (int (r/pick rng (range 8)))
         0 {:command :open-session :session {:id id :project p :instance-id id}}
         (1 2) {:command :record-session-member :name (r/pick rng ["u" "v"]) :member {:lite? (r/pick rng [true false])}}
         3 {:command :record-session-member-left :name (r/pick rng ["u" "v"])}
         (4 5) {:command :open-job :job (str "j" (r/pick rng (range 30))) :type :service :owner {:kind :session :id id}
                :spec {:service (r/pick rng ["app" "app" "pg"])}}
         6 {:command :record-outcome :job (str "j" (r/pick rng (range 30))) :attempt 1 :outcome :completed}
         7 {:command :commit-session-down})]))

(def ^:private question
  {:question "Ship it?" :explored "Looked at it." :recommendation "Yes"
   :options [{:option "Yes" :consequence "It ships."} {:option "No" :consequence "It waits."}]})

(def ^:private asked
  "What a unit's turn writes that ends asking the person."
  [{:command :record-provision-outcome :unit "u" :attempt "p1" :want :up :outcome :done :cwd "/w"}
   {:command :start-job :job "j1" :unit "u" :spec {:executor :fake :instructions "i"}}
   {:command :record-outcome :job "j1" :attempt 1 :outcome :asked :call (assoc question :id "call-1")}
   {:command :raise-operator-ask :ask "a1" :binds #{"j1"} :content question}])

(defn- work-command [rng w]
  (let [k (r/pick rng streams) u (r/pick rng ["u" "v"])]
    (case (int (r/pick rng (range 14)))
      (9 10) [k (r/pick rng asked)]
      11 [k {:command :answer-operator-ask :ask "a1" :answer {:option "Yes"} :by :person}]
      12 [k {:command :withdraw-operator-ask :ask "a1"}]
      13 [k (r/a-choice rng)]
      0 [k {:command :open-unit :unit u :project (subs k 0 1) :goal "g"}]
      1 [k {:command :record-provision-outcome :unit u :attempt "p1" :want :up :outcome (r/pick rng [:done :failed])
            :cwd (str r/home "/sessions/" (subs k 0 1) "/" u) :detail {:message "m"}}]
      2 [k {:command :give-grant :grant :merge :by "person" :position (r/pick rng (range 1 50))}]
      (3 4) [k {:command :queue-landing :unit u}]
      5 [k (r/append {:format :closed :outcome (r/pick rng [:done :dismissed :between-phases]) :by :nido})]
      6 [k (r/append {:format :reopened :stage :in-progress :by :person})]
      7 [k (r/append {:format :blocker :summary "s" :needs "n?" :after "It resumes once you answer."})]
      8 (r/an-entry rng w k))))

(deftest what-winds-down-what-is-queued-and-what-needs-the-person
  (let [seen (atom {})]
    (doseq [seed (range 1 7)]
      (r/call-in-world
       (fn [w]
         (doseq [k streams]
           (r/commit! w k (r/born (subs k 0 1) {:qa nil :landing :push-main})
                      {:command :open-unit :unit "u" :project (subs k 0 1) :goal "g"}))
         (apply r/commit! w "q/a" asked)
         (r/a-walk w seed 160 (fn [rng w] (case (int (r/pick rng (range 4))) 0 (run-command rng) 1 (session-command rng) (work-command rng w)))
                   (fn [i]
                     (doseq [rel [:live-session :winding-down :landing-order :project-gate :board]]
                       (swap! seen update rel (fnil max 0) (count (r/rows w rel))))
                     (is (= [] (r/differences w)) (str "seed " seed " at " i))))
         (is (= {} (r/undeclared w))))))
    (testing "the walk reached each"
      (is (every? pos? (vals @seen)) (pr-str @seen))
      (is (< 1 (:landing-order @seen)) "two changes stood in the queue at once"))))

(deftest a-move-reaches-the-cards-and-the-tally-of-its-own-project-alone
  (r/call-in-world
   (fn [w]
     (doseq [k streams]
       (r/commit! w k (r/born (subs k 0 1) {:qa nil :landing :push-main})
                  {:command :open-unit :unit "u" :project (subs k 0 1) :goal "g"}))
     (let [moved #(into #{} (map ffirst) (r/told w %))]
       (doseq [[k p] [["p/a" "p"] ["q/a" "q"]]]
         (apply r/commit! w k asked)
         (is (= #{p} (moved :gate-tally) (moved :project-gate)))
         (is (= 1 (:n (first (r/rows w :gate-tally {:project p}))))))))))

(deftest an-ask-left-open-on-a-ticket-settled-in-notion-keeps-its-card
  (r/call-in-world
   (fn [w]
     (let [born  (assoc-in (r/born "p" {:qa nil :landing :push-main})
                           [:identity :external-refs] [{:adapter :notion :id "BR-9" :title "t"}])
           row   #(get-in (first (r/rows w :board-row {:ws "p/a"})) [:entry :row])
           cards #(mapv (juxt :about :kind) (r/rows w :project-gate {:project "p"}))
           tally #(mapv (juxt :kind :n) (r/rows w :gate-tally {:project "p"}))
           agree #(is (= [] (r/differences w)))]
       (r/commit! w "p/a" born {:command :open-unit :unit "u" :project "p" :goal "g"})
       (apply r/commit! w "p/a" asked)
       (is (= [true [["a" :ask]] [[:ask 1]]] [(:needs-you (row)) (cards) (tally)]))
       (agree)
       (r/commit! w "p/a" (r/append {:format :notion-status :page-id "p" :status "Done" :by :poller}))
       (is (d/asks-the-person? (r/state w "p/a")) "the core still holds the ask")
       (is (= [:done :parked-at-gate true] ((juxt :stage :engagement :needs-you) (row))))
       (is (= [[["a" :ask]] [[:ask 1]]] [(cards) (tally)]) "an agent waits for the answer, so the card stands")
       (agree)
       (r/commit! w "p/a" (r/append {:format :stage-set :stage :in-progress :by :person}))
       (is (= [true [["a" :ask]] [[:ask 1]]] [(:needs-you (row)) (cards) (tally)])
           "and stands when the ticket is chosen back onto a stage")
       (agree)))))

(deftest an-ask-on-a-ticket-done-in-notion-is-the-persons-until-it-is-answered-or-the-ledger-closes
  (r/call-in-world
   (fn [w]
     (let [born   (assoc-in (r/born "p" {:qa nil :landing :push-main})
                            [:identity :external-refs] [{:adapter :notion :id "BR-9" :title "t"}])
           again  [{:command :resume-job :job "j1"}
                   {:command :record-outcome :job "j1" :attempt 2 :outcome :asked :call (assoc question :id "call-2")}
                   {:command :raise-operator-ask :ask "a2" :binds #{"j1"} :content question}]
           reads  (fn [] [((juxt :stage :engagement :needs-you) (get-in (first (r/rows w :board-row {:ws "p/a"})) [:entry :row]))
                          (mapv (juxt :about :kind (comp :core-ask :gate)) (r/rows w :project-gate {:project "p"}))
                          (mapv (juxt :kind :n) (r/rows w :gate-tally {:project "p"}))])
           asks   (fn [ask] [[:done :parked-at-gate true] [["a" :ask ask]] [[:ask 1]]])
           nobody [[:done :settled false] [] []]
           after! (fn [& commands] (apply r/commit! w "p/a" commands) (is (= [] (r/differences w))) (reads))]
       (after! born {:command :open-unit :unit "u" :project "p" :goal "g"})
       (apply after! asked)
       (is (= (asks "a1") (after! (r/append {:format :notion-status :page-id "p" :status "Done" :by :poller}))))
       (is (= nobody (after! {:command :answer-operator-ask :ask "a1" :answer {:option "Yes"} :by :person})) "answered")
       (is (= (asks "a2") (apply after! again)) "asked again, the ticket still Done")
       (is (= nobody (after! (r/append {:format :closed :outcome :done :by :nido}))) "closed by its ledger")
       (is (d/asks-the-person? (r/state w "p/a")) "while the core still holds the ask")))))

(deftest an-ask-of-a-workstream-whose-ledger-cannot-be-read-keeps-its-card
  (r/call-in-world
   (fn [w]
     (let [cards #(into #{} (map (juxt :about :kind (comp :core-ask :gate) (comp :stage :gate))) (r/rows w :project-gate {:project "p"}))
           both  #{["a" :ask "a1" :awaiting-gate] ["b" :ask "a1" :awaiting-gate]}]
       (doseq [k ["p/a" "p/b"]]
         (apply r/commit! w k (r/born "p" {:qa nil :landing :push-main})
                {:command :open-unit :unit "u" :project "p" :goal "g"} asked))
       (is (= both (cards)))
       (r/commit! w "p/a" (r/append {:format :findings :not "a round"}))
       (is (= :unreadable-ledger (get-in (first (r/rows w :board-row {:ws "p/a"})) [:unreadable :reason])))
       (is (= both (cards)) "its own card and the other workstream's both stand")
       (is (= [2] (mapv :n (r/rows w :gate-tally {:project "p"}))))
       (is (= [] (r/differences w)))
       (testing "answered, it asks nothing"
         (r/commit! w "p/a" {:command :answer-operator-ask :ask "a1" :answer {:option "Yes"} :by :person})
         (is (= #{["b" :ask "a1" :awaiting-gate]} (cards)))
         (is (= [] (r/differences w))))
       (testing "closed for good, whatever the core still holds"
         (r/commit! w "p/b" (r/append {:format :findings :not "a round"}))
         (is (= 1 (count (cards))))
         (r/commit! w "p/b" (r/append {:format :closed :outcome :done :by :nido}))
         (is (= #{} (cards)))
         (is (= [] (r/differences w))))))))
