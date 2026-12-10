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

(deftest a-reaped-attempt-is-classified-and-metered-from-what-its-launcher-kept
  (let [submitted (atom [])
        reads     (atom [])
        kept      {:stderr "fork: retry: Resource temporarily unavailable\n" :forks-refused 2
                   :usage {:cpu-usec {:value 7 :partial false}}}]
    (reconcile/reap! {:states   (constantly {"p/ws" (launched)})
                      :submit   (fn [e] (swap! submitted conj e) nil)
                      :alive?   (constantly false)
                      :live     (constantly {:live #{}})
                      :sample   (fn [_] (throw (ex-info "its process is gone" {})))
                      :kept     (fn [id n] (swap! reads conj [id n]) kept)
                      :now      (constantly 5000)
                      :retry-ms 1})
    (is (= [["p/ws/j" 1]] @reads) "read under the launch id its executor started it with")
    (let [{:keys [command]} (first @submitted)]
      (is (= :failed (:outcome command)))
      (is (= {:reason :resource-exhausted :at 5000 :was {:reason :launcher-gone} :pid-refusals 2}
             (dissoc (:detail command) :message))
          "the host's refusal, kept in its run directory, classifies it as a watched end would")
      (is (= {:cpu-usec {:value 7 :partial false}} (get-in command [:measured :usage]))
          "the usage its launcher kept, no pass having sampled it")
      (let [[s' _ refused] (d/step (launched) (assoc command :now 5000))]
        (is (nil? refused))
        (is (= :failed (get-in s' [:jobs "j" :status])))))
    (testing "nothing kept of it: an ordinary launcher-gone failure"
      (reset! submitted [])
      (reconcile/reap! {:states (constantly {"p/ws" (launched)}) :submit #(swap! submitted conj %)
                        :alive? (constantly false) :live (constantly {:live #{}})
                        :kept (fn [_ _] {:usage {}}) :retry-ms 1})
      (is (= {:reason :launcher-gone} (get-in (first @submitted) [:command :detail]))))))

(def ^:private session-k "session:nido/inst-1")

(deftest a-service-job-whose-attempt-was-never-recorded-is-cancelled-once-its-session-is-down
  (let [opened (-> d/empty-state
                   (step! {:command :open-session :session {:id session-k :project "nido" :instance-id "inst-1"}})
                   (step! {:command :open-job :job "pg" :type :service/pg :owner {:kind :session :id session-k}
                           :spec {} :now 1000}))
        reap   (fn [st] (let [submitted (atom [])]
                          (reconcile/reap! {:states (constantly {session-k st}) :submit #(swap! submitted conj %)
                                            :alive? (constantly false) :live (constantly {:live #{}}) :retry-ms 1})
                          @submitted))]
    (is (empty? (reap opened)) "while its Session is up, its starter may still record it")
    (let [down (step! opened {:command :commit-session-down :now 2000})
          [{:keys [key command]} :as all] (reap down)]
      (is (= 1 (count all)))
      (is (= [(str "outcome/" session-k "/pg/1") :record-outcome :cancelled :session-down]
             [key (:command command) (:outcome command) (get-in command [:detail :reason])]))
      (let [[s' _ refused] (d/step down (assoc command :now 2100))]
        (is (nil? refused) "the core takes it")
        (is (= :cancelled (get-in s' [:jobs "pg" :status])) "its one terminal state")
        (is (empty? (reap s')) "and nothing more is owed")))))

(defn- chat-enc [id]
  {:id id :owner {:kind :session :id session-k} :class :session :driver :darwin :caps {} :capabilities {}})

(deftest a-sessions-chat-enclosure-is-ended-once-a-down-of-its-session-is-committed
  ;; A Session's chat runs in the Enclosure recorded on the Session, ended by the reaper from
  ;; committed state once a down of the Session is committed [session-enclosure] [reap-converges].
  (let [up   (-> d/empty-state
                 (step! {:command :open-session :session {:id session-k :project "nido" :instance-id "inst-1"}})
                 (step! {:command :open-chat-enclosure :enclosure (chat-enc "chat-a") :now 1000}))
        reap (fn [st ends]
               (let [ended (atom []) n (atom 0)]
                 (reconcile/reap! {:states (constantly {session-k st}) :submit (fn [_] nil)
                                   :alive? (constantly false) :live (constantly {:live #{"chat-a" "chat-b"}})
                                   :end! (fn [id] (swap! ended conj id) (nth ends (min (dec (count ends)) (dec (swap! n inc)))))
                                   :retry-ms 1})
                 @ended))]
    (testing "while the Session is up its chat runs, and it is the one the Session runs its chat in"
      (is (empty? (reap up [{:ended true}])))
      (is (= "chat-a" (:id (d/session-chat-enclosure up))))
      (is (= :chat-enclosure-open (:reason (nth (d/step up {:command :open-chat-enclosure
                                                             :enclosure (chat-enc "chat-x") :now 1100}) 2)))
          "a second one is refused while it stands"))
    (let [down  (step! up {:command :commit-session-down :now 2000})
          again (step! down {:command :open-chat-enclosure :enclosure (chat-enc "chat-b") :now 3000})]
      (is (nil? (d/session-chat-enclosure down)) "a down leaves the Session no chat Enclosure")
      (is (= ["chat-a" "chat-a"] (reap down [{:ended false :why "members still live"} {:ended true}]))
          "ended, and ended again until the end is confirmed")
      (is (= ["chat-a"] (reap again [{:ended true}]))
          "only the one opened before the down: the next bring-up's chat runs on")
      (is (= "chat-b" (:id (d/session-chat-enclosure again)))))))

(deftest a-chats-enclosure-is-the-sessions-own
  (let [st (step! d/empty-state {:command :open-session :session {:id session-k :project "nido" :instance-id "inst-1"}})]
    (is (= :chat-enclosure-not-the-sessions
           (:reason (nth (d/step st {:command :open-chat-enclosure
                                     :enclosure (assoc (chat-enc "e") :owner {:kind :operator :id "op"}) :now 1})
                         2))))
    (is (= :not-a-session
           (:reason (nth (d/step d/empty-state {:command :open-chat-enclosure :enclosure (chat-enc "e") :now 1}) 2))))))
