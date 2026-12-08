(ns nido.core.dispatch-test
  "The dispatcher (nido.core.buffer) over the Job machine the domain keeps: Jobs open Pending, are
   admitted while their Requests fit the catalogue, Starved while they do not, and Aborted once a
   trigger's :budget of admitted time runs out."
  (:require [clojure.test :refer [deftest is testing]]
            [nido.core.buffer :as b]
            [nido.core.domain :as d]
            [nido.test.sessions :as sessions]))

(def spec {:executor :fake :instructions "i"})

(defn- step! [s c]
  (let [[s2 _ r] (d/step s c)]
    (assert (nil? r) (pr-str r c))
    s2))

(defn- fire
  "A UnitOfWork `id` of trigger t, opened at `now` under `limits`, its session up and its first job
   started — at `now`, so it opens Pending."
  [id now limits]
  (let [s (reduce step! d/empty-state
                  [{:command :start-unit-of-work :now now
                    :unit-of-work {:id id :project "p" :goal "g" :trigger "t" :limits limits}
                    :spec spec}
                   {:command :record-provision-attempt :unit id :attempt (str "a-" id) :want :up}
                   {:command :record-provision-outcome :unit id :attempt (str "a-" id) :outcome :done :cwd "/w"}])]
    (step! s (merge {:command :start-job :now now} (first (d/first-jobs-owed s))))))

(defn- apply-all
  "`states` ({ws {:state}}) with every envelope's command committed at `now`."
  [states now envelopes]
  (reduce (fn [st {:keys [ws command]}] (update-in st [ws :state] step! (assoc command :now now)))
          states envelopes))

(defn- job-state [states ws] (get-in (first (vals (get-in states [ws :state :jobs]))) [:machine :state]))

(def in-flight-1 {:resource "trigger:p/t" :capacity 1})

(deftest a-fire-past-the-cap-is-starved-and-admitted-in-arrival-order-as-units-free
  (let [states {"work:p/a" {:state (fire "a" 100 in-flight-1)}
                "work:p/b" {:state (fire "b" 200 in-flight-1)}
                "work:p/c" {:state (fire "c" 300 in-flight-1)}}]
    (is (= #{:pending} (set (map #(job-state states %) (keys states)))) "every job opens Pending")
    (let [ds (remove nil? (#'b/dispatch states 400 (constantly true)))
          s1 (apply-all states 400 ds)]
      (is (= {:admit-job ["work:p/a"] :starve-job ["work:p/b" "work:p/c"]}
             (update-vals (group-by (comp :command :command) ds) #(mapv :ws %)))
          "the oldest fire is admitted; the ones past the cap are kept waiting, not refused")
      (is (= :running (job-state s1 "work:p/a")))
      (is (empty? (remove nil? (#'b/dispatch s1 500 (constantly true)))) "while the unit is held, nothing moves — and nothing is starved twice")
      (testing "the running fire's end frees its unit, and the next to arrive takes it, unfired again"
        (let [job (key (first (get-in s1 ["work:p/a" :state :jobs])))
              s2  (update-in s1 ["work:p/a" :state] step! {:command :record-outcome :job job :attempt 1
                                                           :outcome :completed :now 600})
              ds2 (remove nil? (#'b/dispatch s2 700 (constantly true)))]
          (is (= [["work:p/b" :admit-job]] (mapv (juxt :ws (comp :command :command)) ds2)))
          (let [s3 (apply-all s2 700 ds2)]
            (is (= :starved (job-state s3 "work:p/c")))
            (is (empty? (remove nil? (#'b/dispatch s3 750 (constantly true))))
                "one unit frees one fire: the third still waits while the second runs")
            (testing "and the second's end frees the unit for the third, the last to arrive, unfired again"
              (let [job-b (key (first (get-in s3 ["work:p/b" :state :jobs])))
                    s4    (update-in s3 ["work:p/b" :state] step! {:command :record-outcome :job job-b :attempt 1
                                                                   :outcome :completed :now 800})
                    ds3   (remove nil? (#'b/dispatch s4 900 (constantly true)))
                    s5    (apply-all s4 900 ds3)]
                (is (= [["work:p/c" :admit-job]] (mapv (juxt :ws (comp :command :command)) ds3)))
                (is (= :running (job-state s5 "work:p/c")))
                (is (= [1 1 1] (mapv #(count (get-in s5 [% :state :jobs])) ["work:p/a" "work:p/b" "work:p/c"]))
                    "each fire still holds the one Job it opened: none was fired again")))))))))

(deftest every-job-requests-the-machine-s-memory-and-waits-for-its-lease
  (let [s (fire "a" 100 nil)
        t (first (vals (:jobs s)))]
    (is (= [d/memory-request] (get-in t [:machine :requests])) "a Job of no trigger's cap still asks for memory")
    (is (= :pending (get-in t [:machine :state])))
    (is (not (d/attempt-awaited? t)) "and nothing starts before the dispatcher admits it")
    (testing "admitted once the machine's gate leases it"
      (let [held (atom [])
            ds (remove nil? (#'b/dispatch {"work:p/a" {:state s}} 200 (fn [k kind] (swap! held conj [k kind]) true)))]
        (is (= [{:command :admit-job :job (:id t)}] (mapv :command ds)))
        (is (= [:agent-run] (map second @held)) "the lease taken is of the Request's kind")))
    (testing "starved while it does not, with no command but the one marking it so"
      (let [ds (remove nil? (#'b/dispatch {"work:p/a" {:state s}} 200 (constantly false)))]
        (is (= [{:command :starve-job :job (:id t)}] (mapv :command ds)))))
    (testing "a count that does not fit takes no lease"
      (let [a (fire "a" 100 in-flight-1)
            a (step! a {:command :admit-job :job (key (first (:jobs a))) :now 100})
            held (atom 0)
            ds (remove nil? (#'b/dispatch {"work:p/a" {:state a} "work:p/b" {:state (fire "b" 110 in-flight-1)}} 200
                                          (fn [_ _] (swap! held inc) true)))]
        (is (= [:starve-job] (mapv (comp :command :command) ds)))
        (is (= 0 @held) "the trigger's unit is taken: the machine is never asked")))))

(deftest a-pending-job-s-attempt-is-not-started
  (let [t (first (vals (:jobs (fire "a" 100 in-flight-1))))]
    (is (= :pending (get-in t [:machine :state])))
    (is (not (d/attempt-awaited? t)) "the runner starts nothing the dispatcher has not admitted")))

(deftest a-trigger-s-budget-aborts-the-job-once-its-admitted-time-runs-out
  (let [fired  (fire "a" 100 {:budget-ms 1000})
        job    (key (first (:jobs fired)))
        states {"work:p/a" {:state (step! fired {:command :admit-job :job job :now 100})}}]
    (is (empty? (remove nil? (#'b/dispatch states 1099 (constantly true)))) "admitted at 100: 999ms spent of 1000")
    (let [ds (remove nil? (#'b/dispatch states 1100 (constantly true)))
          s  (apply-all states 1100 ds)
          t  (get-in s ["work:p/a" :state :jobs job])]
      (is (= [{:command :expire-job :job job :clock :budget}] (mapv :command ds)))
      (is (= :aborted (get-in t [:machine :state])))
      (is (= [:cancelled :budget] [(:status t) (:ended-by t)]) "cancelled as a store cancel is, so the runner ends its Attempt")
      (is (= :finished (get-in s ["work:p/a" :state :units "a" :status])) "and its UnitOfWork is over"))))

(deftest held-time-spends-no-budget-and-a-held-job-holds-no-unit
  (let [ws  (reduce step! d/empty-state
                    (concat (sessions/ready {:command :open-unit :unit "u" :project "p" :goal "g"
                                             :limits {:resource "drain:p/w" :capacity 1 :budget-ms 1000}}
                                            "/w")
                            [{:command :start-job :job "j" :unit "u" :spec spec :now 0}]))
        ws  (step! ws {:command :admit-job :job "j" :now 0})
        ws  (step! ws {:command :record-outcome :job "j" :attempt 1 :outcome :asked :now 900
                       :call {:id "c" :question "q?"}})
        t   (get-in ws [:jobs "j"])]
    (is (= :held (get-in t [:machine :state])))
    (is (empty? (remove nil? (#'b/dispatch {"w" {:state ws}} 50000 (constantly true)))) "Held: no budget runs")
    (let [other (reduce step! d/empty-state
                        (concat (sessions/ready {:command :open-unit :unit "v" :project "p" :goal "g"
                                                 :limits {:resource "drain:p/w" :capacity 1}}
                                                "/w")
                                [{:command :start-job :job "k" :unit "v" :spec spec :now 10}]))]
      (is (= [{:command :admit-job :job "k"}]
             (mapv :command (remove nil? (#'b/dispatch {"w" {:state ws} "x" {:state other}} 50000 (constantly true)))))
          "the held job's unit of the drain's resource is free for another"))))

(deftest a-job-folded-from-before-jobs-were-admitted-reads-as-admitted
  (let [s (step! (reduce step! d/empty-state (sessions/ready {:command :open-unit :unit "u" :project "p" :goal "g"} "/w"))
                 {:command :start-job :job "j" :unit "u" :spec spec})
        t (get-in s [:jobs "j"])]
    (is (nil? (:machine t)))
    (is (d/attempt-awaited? t))
    (is (= :job-not-admissible (:reason (nth (d/step s {:command :admit-job :job "j" :now 1}) 2))))))

(deftest a-trigger-s-limits-bound-the-unit-its-fire-opens
  (let [fire-unit (requiring-resolve 'nido.coordinator.work/fire-unit)
        trigger   {:name :triage :skill :triage-bug :payload "t {{event/id}}"
                   :max-in-flight 2 :limits {:budget "1h" :max-failures 3}}]
    (is (= {:resource "trigger:brian/triage" :capacity 2 :budget-ms 3600000}
           (:limits (fire-unit {:project :brian :trigger trigger :payload {:id "x"}} "u" "g"))))
    (is (= {:budget-ms 3600000}
           (:limits (fire-unit {:project :brian :trigger (dissoc trigger :max-in-flight) :payload {:id "x"}} "u" "g")))
        "a trigger with no :max-in-flight holds no resource, and its :budget still bounds every job")))
