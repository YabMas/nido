(ns nido.core.settle-test
  "A settled Job holds only what a reader of a settled Job reads: no executor payload, and a client
   Job only among its stream's newest `d/settled-client-jobs-held` to settle."
  (:require [clojure.test :refer [deftest is testing]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [nido.core.domain :as d]))

(def ^:private n d/settled-client-jobs-held)

(defn- step!
  "`state` after `command`, which must be admitted, and its events."
  [state command]
  (let [[s es refused] (d/step state command)]
    (is (nil? refused) (pr-str command refused))
    [s es]))

(defn- steps!
  "[state events] after `commands` from `[state events]`."
  [[state events] commands]
  (reduce (fn [[s es] c] (let [[s2 e] (step! s c)] [s2 (into es e)])) [state events] commands))

(def ^:private op-k "operator:test")
(def ^:private op-owner {:kind :operator :id op-k})

(def ^:private operator
  (steps! [d/empty-state []] [{:command :open-operator :operator {:id op-k} :now 1}]))

(defn- opened [id t]
  {:command :open-job :job id :type :test-suite :owner op-owner :budget-ms 60000
   :spec {:argv ["bb" "nido:test"] :cwd "/w"} :now t})

(defn- run-client
  "A client Job opened, admitted and completed at `t`."
  [id t]
  [(opened id t)
   {:command :admit-job :job id :now (+ t 1)}
   {:command :record-outcome :job id :attempt 1 :outcome :completed :now (+ t 2)}])

(defn- id [i] (format "suite-%04d" i))

(defn- ran
  "The operator stream after `k` client Jobs ran one after another, and every event."
  [k]
  (steps! operator (mapcat #(run-client (id %) (* 10 (inc %))) (range k))))

(deftest a-settled-job-sheds-its-executor-payload
  (let [[s] (steps! operator [(opened "j" 10) {:command :admit-job :job "j" :now 11}])]
    (is (= ["bb" "nido:test"] (get-in s [:jobs "j" :spec :argv])) "a running Job keeps what its executor runs")
    (let [[s2 es] (step! s {:command :record-outcome :job "j" :attempt 1 :outcome :completed :now 12})]
      (is (= [{:event :jobs-settled :jobs ["j"]}] (filter #(= :jobs-settled (:event %)) es)))
      (is (= {:cwd "/w"} (get-in s2 [:jobs "j" :spec])) "settled: the payload goes, the rest of its spec stays")
      (is (= :completed (get-in s2 [:jobs "j" :status])))))
  (testing "a cancelled Job whose Attempt is still awaited keeps it until that Attempt's exit is recorded"
    (let [[s] (steps! operator [(opened "j" 10) {:command :admit-job :job "j" :now 11}
                                {:command :record-attempt :job "j" :attempt 1 :enclosure "e" :now 12
                                 :bound {:launcher {:pid 1}}}
                                {:command :expire-job :job "j" :clock :budget :now 70000}])]
      (is (= :cancelled (get-in s [:jobs "j" :status])))
      (is (not (d/job-settled? (get-in s [:jobs "j"]))))
      (is (some? (get-in s [:jobs "j" :spec :argv])))
      (let [[s2] (step! s {:command :record-outcome :job "j" :attempt 1 :outcome :failed :now 70001})]
        (is (d/job-settled? (get-in s2 [:jobs "j"])))
        (is (nil? (get-in s2 [:jobs "j" :spec :argv]))))))
  (testing "a conductor's turn sheds its prompt and is never retired"
    (let [[s] (steps! [d/empty-state []]
                      (mapcat (fn [i] [{:command :start-job :job (str "c" i) :unit nil
                                        :spec {:executor :fake :instructions "the brief"}}
                                       {:command :record-outcome :job (str "c" i) :outcome :completed}])
                              (range (+ n 3))))]
      (is (= (+ n 3) (count (:jobs s))) "a workstream's own turns stay its history")
      (is (every? #(nil? (get-in % [:spec :instructions])) (vals (:jobs s))))
      (is (every? #(= :fake (get-in % [:spec :executor])) (vals (:jobs s)))))))

(deftest a-stream-holds-its-newest-settled-client-jobs
  (let [k      (+ n 7)
        [s es] (ran k)]
    (is (= (set (map id (range 7 k))) (set (keys (:jobs s)))) "the oldest seven to settle left")
    (is (= (mapv id (range 7 k)) (:settled-clients s)) "held in the order they settled")
    (is (= s (d/fold es)) "the state is the fold of its events, retirement included")
    (testing "every Job held keeps the ordinal it started at, counted over every Job ever opened"
      (is (every? (fn [i] (= i (get-in s [:jobs (id i) :started]))) (range 7 k)))
      (is (= k (:job-seq s))))
    (testing "a Job opened after keeps counting on"
      (let [[s2] (step! s (opened "next" 100000))]
        (is (= k (get-in s2 [:jobs "next" :started])))))))

(deftest the-settled-clients-held-keep-no-more-than-their-ids
  (let [[s] (ran (* 3 n))]
    (is (= n (count (:settled-clients s))))
    (is (instance? clojure.lang.PersistentVector (:settled-clients s))
        "a vector of its own, never a subvec keeping every id it was cut from")))

(deftest the-job-just-settled-is-held-however-old
  (let [[s] (steps! operator [(opened "old" 1) {:command :admit-job :job "old" :now 2}])
        [s]  (steps! [s []] (mapcat #(run-client (id %) (* 10 (inc %))) (range n)))
        [s2] (step! s {:command :record-outcome :job "old" :attempt 1 :outcome :completed :now 999999})]
    (is (contains? (:jobs s2) "old") "the newest to settle, whenever it started")
    (is (not (contains? (:jobs s2) (id 0))) "the oldest to settle before it left")
    (is (zero? (get-in s2 [:jobs "old" :started])))))

(deftest a-sessions-service-jobs-are-never-retired
  (let [sk "session:nido/inst-1"
        [s] (steps! [d/empty-state []]
                    (into [{:command :open-session :session {:id sk :project "nido" :instance-id "inst-1"}}]
                          (mapcat (fn [i] [{:command :open-job :job (str "pg" i) :type :service/pg
                                            :owner {:kind :session :id sk} :spec {} :now (inc i)}
                                           {:command :record-outcome :job (str "pg" i) :attempt 1
                                            :outcome :completed :now (+ 2 i)}])
                                  (range (+ n 2)))))]
    (is (= (+ n 2) (count (:jobs s))) "the reaper reads their Enclosures until the Session is down")))

;; ── late facts ───────────────────────────────────────────────────────────────

(def ^:private late-event
  "An event of a kind that moves a Job already opened, naming `job`."
  (gen/let [kind    (gen/elements [:job-admitted :job-starved :job-unadmitted :job-expired :job-asked :job-resumed
                                   :job-ended :job-exhausted :attempt-recorded :attempt-stuck
                                   :attempt-exited :attempt-metered])
            attempt (gen/choose 1 3)
            at      (gen/large-integer* {:min 1 :max 10000000})]
    {:event kind :attempt attempt :at at :outcome :completed :clock :budget :reason :alive
     :enclosure "e" :bound {:launcher {:pid 1}} :tokens {"m" {:input 1}} :usage {}
     :call {:id "c" :question "?"} :detail {:reason :late}}))

(def ^:private late-command
  "A report about an Attempt of `job` arriving after it settled."
  (gen/let [kind    (gen/elements [:record-outcome :record-stuck :record-attempt :admit-job :expire-job])
            attempt (gen/choose 1 3)
            outcome (gen/elements [:completed :failed :cancelled])]
    {:command kind :attempt attempt :outcome outcome :now 9000000 :clock :budget :reason :alive
     :enclosure "e" :bound {:launcher {:pid 1}}}))

(deftest a-late-fact-for-a-retired-job-changes-nothing
  (let [[s] (ran (+ n 3))
        retired (map id (range 3))]
    (is (not-any? #(contains? (:jobs s) %) retired))
    (is (:pass? (tc/quick-check
                 200
                 (prop/for-all [job (gen/elements retired) e late-event]
                   (= s (d/evolve s (assoc e :job job)))))))
    (testing "decided late, it is refused and changes nothing; a meter alone is kept for its row"
      (is (:pass? (tc/quick-check
                   200
                   (prop/for-all [job (gen/elements retired) c late-command]
                     (let [[s2 es refused] (d/step s (assoc c :job job))]
                       (and (= s s2) (nil? (get-in s2 [:jobs job]))
                            (if refused
                              (= :no-such-job (:reason refused))
                              (and (= #{:attempt-metered :job-metered} (set (map :event es)))
                                   (= job (:job (first es))))))))))))))

(deftest a-late-fact-for-a-shed-job-is-handled-as-before
  (let [[s] (ran 1)
        j   (id 0)
        t   (get-in s [:jobs j])]
    (is (d/job-settled? t))
    (is (:pass? (tc/quick-check
                 200
                 (prop/for-all [c late-command]
                   (let [[s2 _ refused] (d/step s (assoc c :job j))]
                     (and (some? refused) (= s s2)))))))
    (testing "a meter for an Attempt the Job has none of amends its row, and changes no payload"
      (let [[s2 es refused] (d/step s {:command :record-outcome :job j :attempt 1 :outcome :failed :now 99
                                       :measured {:tokens {"m" {:input 3}}}})]
        (is (nil? refused))
        (is (= [:attempt-metered :job-metered] (mapv :event es)))
        (is (nil? (get-in s2 [:jobs j :spec :argv])))))))

(deftest a-retired-jobs-id-is-never-another-jobs
  (let [[s] (ran (+ n 1))
        j   (id 0)]
    (is (not (contains? (:jobs s) j)) "retired")
    (is (= :job-exists (:reason (nth (d/step s (assoc (opened j 999999) :job-recorded? true)) 2)))
        "the writer's word that the stream has its row refuses the id")
    (is (nil? (nth (d/step s (assoc (opened "fresh" 999999) :job-recorded? false)) 2))
        "an id with no row is opened")))
