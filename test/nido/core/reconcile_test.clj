(ns nido.core.reconcile-test
  "The reaper (nido.core.reconcile/reap!): it commits nothing resting on an Enclosure until its
   reading has answered and its end is confirmed [reap-converges], and every outcome it commits
   carries the Enclosure's meter [every-attempt-is-metered]."
  (:require [clojure.test :refer [deftest is testing]]
            [nido.core.domain :as d]
            [nido.core.reconcile :as reconcile]))

(defn- step! [s c]
  (let [[s2 _ r] (d/step s c)]
    (assert (nil? r) (pr-str r c))
    s2))

(def ^:private launcher {:host "elsewhere-but-asked" :pid 1 :process-started 0})

(defn- launched
  "A workstream whose Job j's Attempt is recorded in Enclosure e1, bound to `launcher`."
  []
  (-> (assoc d/empty-state :identity {:project :p :created-at "2026-12-10T00:00:00Z"})
      (step! {:command :open-job :job "j" :type :review-judge :owner {:kind :workstream :id "p/ws"}
              :budget-ms 60000 :spec {} :now 100 :stream "p/ws"})
      (step! {:command :admit-job :job "j" :now 110})
      (step! {:command :record-attempt :job "j" :attempt 1 :enclosure "e1"
              :bound {:launcher launcher} :now 120})))

(deftest a-launcher-s-death-is-committed-only-once-its-enclosure-is-ended
  (let [log      (atom [])
        lives    (atom [{:unavailable true :why "ps did not answer"} {:live #{"e1"}}])
        ends     (atom [{:ended false :why "members still live"} {:ended true}])
        next!    (fn [a] (let [x (first @a)] (when (next @a) (swap! a rest)) x))]
    (reconcile/reap! {:states   (constantly {"p/ws" (launched)})
                      :submit   (fn [e] (swap! log conj [:submit e]) nil)
                      :alive?   (constantly false)
                      :live     (fn [] (let [r (next! lives)] (swap! log conj [:live r]) r))
                      :end!     (fn [id] (let [r (next! ends)] (swap! log conj [:end id r]) r))
                      :sample   (fn [_] {:usage {:cpu-usec {:value 42 :partial false}}})
                      :retry-ms 1})
    (let [kinds (mapv first @log)
          submit-at (.indexOf kinds :submit)]
      (is (= [:live :live :end :end :submit] (take 5 kinds))
          "read again until answered, ended again until confirmed, and only then committed")
      (is (pos? submit-at))
      (let [[_ {:keys [command]}] (nth @log submit-at)]
        (is (= [:record-outcome "j" :failed :launcher-gone]
               [(:command command) (:job command) (:outcome command) (get-in command [:detail :reason])]))
        (is (= {:cpu-usec {:value 42 :partial false}} (get-in command [:measured :usage]))
            "its Enclosure's meter rides on the outcome")))))

(deftest nothing-is-committed-while-the-reading-never-answers
  (let [submitted (atom [])
        n (atom 0)]
    (reconcile/reap! {:states   (constantly {"p/ws" (launched)})
                      :submit   (fn [e] (swap! submitted conj e) nil)
                      :alive?   (constantly false)
                      :live     (fn [] {:unavailable true :why "no"})
                      :end!     (fn [_] {:ended true})
                      :retry-ms 1
                      :stop?    #(> (swap! n inc) 3)})
    (is (empty? @submitted) "the Job stays awaited: its processes may still run")))

(deftest a-client-job-whose-opener-is-gone-before-its-attempt-is-recorded-is-cancelled
  (let [opened   (-> (assoc d/empty-state :identity {:project :p :created-at "2026-12-10T00:00:00Z"})
                     (step! {:command :open-job :job "j" :type :review-judge :owner {:kind :workstream :id "p/ws"}
                             :budget-ms 60000 :spec {} :now 100 :stream "p/ws" :launcher launcher}))
        admitted (step! opened {:command :admit-job :job "j" :now 110})]
    (doseq [[what st] [["Pending" opened] ["admitted, nothing started" admitted]]]
      (testing what
        (let [submitted (atom [])]
          (reconcile/reap! {:states   (constantly {"p/ws" st})
                            :submit   (fn [e] (swap! submitted conj e) nil)
                            :alive?   (constantly false)
                            :live     (constantly {:live #{}})
                            :retry-ms 1})
          (is (= [["outcome/p/ws/j/1" :record-outcome :cancelled :opener-gone]]
                 (mapv (fn [{:keys [key command]}] [key (:command command) (:outcome command)
                                                    (get-in command [:detail :reason])])
                       @submitted)))
          (let [[s' _ refused] (d/step st (assoc (:command (first @submitted)) :now 200))]
            (is (nil? refused) "the core takes it")
            (is (= :cancelled (get-in s' [:jobs "j" :status])))))))
    (testing "an opener still running leaves it waiting"
      (let [submitted (atom [])]
        (reconcile/reap! {:states (constantly {"p/ws" opened}) :submit #(swap! submitted conj %)
                          :alive? (constantly true) :live (constantly {:live #{}}) :retry-ms 1})
        (is (empty? @submitted))))))
