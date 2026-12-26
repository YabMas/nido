(ns nido.core.domain-test
  (:require [clojure.test :refer [deftest is testing]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [clojure.string :as str]
            [nido.core.domain :as d]
            [nido.core.facts :as facts]
            [nido.core.fold :as fold]
            [nido.core.job :as job]
            [nido.test.sessions :as sessions]))

(def ready {:question "Go?" :explored "tried A and B" :options [{:option "A" :consequence "x"}] :recommendation "A"})
(def spec {:executor :fake :instructions "do the thing"})

(defn resolve-command
  "A generated command as it is sent against `state`: a conductor job's :whole-inbox becomes the
   inbox's items; a :lapse-review-claim's :until :held becomes the lease the claim `state` holds was
   taken with, and one not already stamped is stamped with that lease, as control would hold it
   had nothing renewed it."
  [state c]
  (let [lease (when-let [{l :loop u :lease-until} (:review-claim state)] {:loop l :until u})]
    (cond-> c
      (= :whole-inbox (:hears c)) (assoc :hears (vec (keys (:inbox state))))
      (= :held (:until c)) (assoc :until (:until lease))
      (and (= :lapse-review-claim (:command c)) (not (contains? c :lease))) (assoc :lease lease))))


(defn- run
  "Apply `commands` in order, asserting each is admitted; the resulting state and every event."
  [commands]
  (reduce (fn [[state events] c]
            (let [c (resolve-command state c)
              [s es refused] (d/step state c)]
              (is (nil? refused) (str "refused " (pr-str c) " -> " (pr-str refused)))
              [s (into events es)]))
          [d/empty-state []] (sessions/expand commands)))

(defn- run-through-the-log
  "The state the core holds after `commands`: each one's events written as the log's rows, and the
   rows folded back, as the store commits them."
  [commands]
  (let [blobs (atom {})
        put   (fn [v] (let [k (str "blob-" (count @blobs))] (swap! blobs assoc k v) k))]
    (binding [fold/*fetch* (fn [k] (get @blobs k))]
      (loop [cs (map-indexed vector (sessions/expand commands)), ctx {:known (constantly true)}, acc nil]
        (if-let [[tx c] (first cs)]
          (let [state (or (fold/state acc) d/empty-state)
                [_ es refused] (d/step state (resolve-command state c))
                _ (is (nil? refused) (str "refused " (pr-str c) " -> " (pr-str refused)))
                {:keys [rows ctx]} (facts/translate (assoc-in ctx [:states "p/w"] state) "p/w" tx es put)]
            (recur (rest cs) ctx
                   (:acc (fold/finish (reduce fold/apply-row acc
                                              (map-indexed (fn [i [rel row]] (assoc row :f rel :ws "p/w" :tx tx :i i)) rows))
                                      "p/w" nil))))
          (fold/state acc))))))

(defn- steps
  "Apply `commands` to `state` in order, `sessions/expand`ed, asserting each is admitted; the state."
  [state commands]
  (reduce (fn [s c] (let [[s2 _ r] (d/step s c)] (is (nil? r) (pr-str c r)) s2))
          state (sessions/expand commands)))

(defn- refusal [state command] (:reason (nth (d/step state command) 2)))

(def two-units
  [{:command :open-unit :unit "brian" :project "brian" :goal "g1" :session-cwd "/w"}
   {:command :open-unit :unit "babel" :project "babel" :goal "g2" :session-cwd "/w"}])

(deftest an-ask-halts-the-unit
  (let [[s] (run (conj two-units
                       {:command :start-job :job "t1" :unit "brian" :spec spec}
                       {:command :record-outcome :job "t1" :outcome :asked :call {:id "c1" :question "Go?"}}))]
    (testing "an asked job is active, so no further job starts on its unit"
      (is (= :unit-has-active-job (refusal s {:command :start-job :job "t2" :unit "brian" :spec spec}))))
    (testing "a sibling unit is unaffected"
      (is (nil? (refusal s {:command :start-job :job "t3" :unit "babel" :spec spec}))))
    (testing "an asked job reports nothing further"
      (is (= :job-not-running (refusal s {:command :record-outcome :job "t1" :outcome :completed}))))))

(deftest the-buffer-disposes-of-a-unit-ask-in-exactly-one-way
  (let [[s] (run (conj two-units
                       {:command :start-job :job "t1" :unit "brian" :spec spec}
                       {:command :record-outcome :job "t1" :outcome :asked :call {:id "c1" :question "Go?"}}))
        [s2] (d/step s {:command :answer-call :job "t1" :answer "yes"})]
    (is (= :resolved (get-in s2 [:jobs "t1" :status])) "answering records the resolution")
    (is (= {:answered "yes"} (get-in s2 [:jobs "t1" :resolution])))
    (is (= :job-not-asked (refusal s2 {:command :answer-call :job "t1" :answer "again"}))
        "a call is resolved once")
    (is (= :unit-has-active-job (refusal s2 {:command :start-job :job "t2" :unit "brian" :spec spec}))
        "a resolved job still holds its unit")
    (let [[s3 events] (d/step s2 {:command :resume-job :job "t1"})]
      (is (= [{:event :job-resumed :job "t1"}] events) "resuming is recorded before it is attempted")
      (is (= :running (get-in s3 [:jobs "t1" :status]))))))

(deftest a-resolved-conductor-turn-waits-for-the-conductor
  (let [[s] (run [{:command :start-job :job "k1" :unit nil :spec spec}
                  {:command :record-outcome :job "k1" :outcome :asked :call {:id "c" :question "Go?"}}
                  {:command :raise-operator-ask :ask "a1" :binds ["k1"] :content ready}
                  {:command :start-job :job "k2" :unit nil :spec spec}
                  {:command :answer-operator-ask :ask "a1" :answer "x"}])]
    (is (= :resolved (get-in s [:jobs "k1" :status])) "the person's answer is never refused")
    (is (= :conductor-job-running (refusal s {:command :resume-job :job "k1"})))
    (let [[s2] (d/step s {:command :record-outcome :job "k2" :outcome :completed})]
      (is (nil? (refusal s2 {:command :resume-job :job "k1"}))))))

(deftest a-conductor-ask-goes-to-the-person
  (let [[s] (run [{:command :start-job :job "k1" :unit nil :spec spec}
                  {:command :record-outcome :job "k1" :outcome :asked :call {:id "c" :question "Go?"}}])]
    (is (= :conductor-ask-goes-to-the-person (refusal s {:command :answer-call :job "k1" :answer "x"})))
    (is (= :conductor-ask-goes-to-the-person (refusal s {:command :return-call :job "k1" :instructions "x"})))
    (testing "an asked conductor job does not count against the conductor's one running job"
      (is (nil? (refusal s {:command :start-job :job "k2" :unit nil :spec spec}))))
    (let [[s2] (d/step s {:command :start-job :job "k2" :unit nil :spec spec})]
      (is (= :conductor-job-running (refusal s2 {:command :start-job :job "k3" :unit nil :spec spec}))))))

(deftest operator-asks-live-with-their-calls
  (let [[s] (run (conj two-units
                       {:command :start-job :job "t1" :unit "brian" :spec spec}
                       {:command :start-job :job "t2" :unit "babel" :spec spec}
                       {:command :record-outcome :job "t1" :outcome :asked :call {:id "c1" :question "Go?"}}
                       {:command :record-outcome :job "t2" :outcome :asked :call {:id "c2" :question "Go?"}}
                       {:command :raise-operator-ask :ask "a1" :binds ["t1" "t2"] :content ready}))]
    (testing "a bound call is the person's, not the buffer's"
      (is (= :call-bound-by-operator-ask (refusal s {:command :answer-call :job "t1" :answer "x"}))))
    (testing "answering resolves every bound call in one commit"
      (let [[s2] (d/step s {:command :answer-operator-ask :ask "a1" :answer "go"})]
        (is (= :answered (get-in s2 [:operator-asks "a1" :status])))
        (is (= #{:resolved} (set (map #(get-in s2 [:jobs % :status]) ["t1" "t2"]))))
        (is (empty? (d/violations s2)))))
    (testing "withdrawing resolves every bound call with a refusal and its reason"
      (let [[s2] (d/step s {:command :withdraw-operator-ask :ask "a1" :reason "premise moved"})]
        (is (= {:refused "premise moved"} (get-in s2 [:jobs "t2" :resolution])))))
    (testing "an ask binds at least one call, and is decision-ready"
      (is (= :ask-binds-no-call (refusal s {:command :raise-operator-ask :ask "a2" :binds [] :content ready})))
      (let [[s3] (run (conj two-units
                            {:command :start-job :job "t9" :unit "brian" :spec spec}
                            {:command :record-outcome :job "t9" :outcome :asked :call {:id "c" :question "Go?"}}))]
        (is (nil? (refusal s3 {:command :raise-operator-ask :ask "a3" :binds ["t9"]
                               :content (dissoc ready :recommendation)}))
            "a recommendation is optional")
        (is (= :ask-not-decision-ready
               (refusal s3 {:command :raise-operator-ask :ask "a3" :binds ["t9"]
                            :content (dissoc ready :explored)}))
            "what the answer depends on is not")
        (testing "several decisions are ready as questions of their own, each with a question"
          (let [several (-> ready (dissoc :options)
                            (assoc :questions [{:question "a?" :options [{:option "x" :consequence "That is what happens."}]} {:question "b?"}]))]
            (is (nil? (refusal s3 {:command :raise-operator-ask :ask "a3" :binds ["t9"] :content several})))
            (is (= :ask-not-decision-ready
                   (refusal s3 {:command :raise-operator-ask :ask "a3" :binds ["t9"]
                                :content (assoc several :questions [{:question " "}])})))))))))

(deftest a-malformed-ask-never-reaches-the-person
  (let [long-q (str (apply str (repeat 240 "x")) "?")]
    (testing "ask-problems names each field whose question breaks the form, and none when all hold"
      (is (= [] (d/ask-problems ready)))
      (is (= [] (d/ask-problems (assoc ready :question (str (apply str (repeat 239 "x")) "?")))) "240 is the cap, inclusive")
      (is (re-find #"^`question` is 241 characters" (first (d/ask-problems (assoc ready :question long-q)))))
      (is (re-find #"^`question` is more than one line" (first (d/ask-problems (assoc ready :question "The loop stopped.\nGo?")))))
      (is (re-find #"^`question` does not end in '\?'" (first (d/ask-problems (assoc ready :question "Pick one")))))
      (is (re-find #"^`question` is missing" (first (d/ask-problems (dissoc ready :question)))))
      (is (= 1 (count (d/ask-problems {:question "Two?" :questions [{:question "A?"} {:question "b"}]}))))
      (is (re-find #"^`questions` entry 2" (first (d/ask-problems {:question "Two?" :questions [{:question "A?"} {:question "b"}]})))))
    (let [[s] (run (conj two-units {:command :start-job :job "t1" :unit "brian" :spec spec}))]
      (testing "a job reporting an ask whose question breaks the form ended :failed, its problems in the detail"
        (let [[s2 es] (d/step s {:command :record-outcome :job "t1" :outcome :asked :call {:id "c" :question long-q}})]
          (is (= :failed (get-in s2 [:jobs "t1" :status])))
          (is (= :ask-malformed (get-in (first es) [:detail :reason])))
          (is (re-find #"`question`" (first (get-in (first es) [:detail :problems]))))))
      (testing "a well-formed one with no recommendation asks"
        (let [[s2] (d/step s {:command :record-outcome :job "t1" :outcome :asked
                              :call {:id "c" :question "Go?" :explored "x" :options [{:option "y" :consequence "That is what happens."}]}})]
          (is (= :asked (get-in s2 [:jobs "t1" :status]))))))
    (let [[s] (run (conj two-units
                         {:command :start-job :job "t1" :unit "brian" :spec spec}
                         {:command :record-outcome :job "t1" :outcome :asked :call {:id "c" :question "Go?"}}))
          raised (fn [content] (nth (d/step s {:command :raise-operator-ask :ask "a" :binds ["t1"] :content content}) 2))]
      (testing "decide refuses a malformed operator ask, naming each field under :problems"
        (let [r (raised (-> ready (assoc :question long-q) (dissoc :explored :options)))]
          (is (= :ask-not-decision-ready (:reason r)))
          (is (= 3 (count (:problems r))))
          (is (some #(str/starts-with? % "`question`") (:problems r)))
          (is (some #(str/starts-with? % "`explored`") (:problems r)))
          (is (some #(str/includes? % "`options`") (:problems r)))))
      (testing "and admits a well-formed one without a recommendation"
        (is (nil? (raised (dissoc ready :recommendation))))))
    (testing "decide refuses a malformed conductor stop the same way"
      (let [r (nth (d/step d/empty-state {:command :raise-conductor-stop :ask "s" :content (assoc ready :question "Wake it")}) 2)]
        (is (= :ask-not-decision-ready (:reason r)))
        (is (re-find #"^`question`" (first (:problems r))))))))

(deftest an-ask-about-a-unit-holds-it
  (let [[s] (run (conj two-units
                       {:command :start-job :job "k1" :unit nil :spec spec}
                       {:command :record-outcome :job "k1" :outcome :asked :call {:id "c" :question "Go?"}}
                       {:command :raise-operator-ask :ask "a1" :binds ["k1"] :concerns "babel" :content ready}))]
    (is (= :unit-has-open-operator-ask (refusal s {:command :start-job :job "t1" :unit "babel" :spec spec})))
    (is (nil? (refusal s {:command :start-job :job "t1" :unit "brian" :spec spec})))))

(deftest a-hold-takes-the-unit-over-in-one-commit
  (let [[s] (run (conj two-units
                       {:command :start-job :job "t1" :unit "brian" :spec spec}
                       {:command :start-job :job "t2" :unit "babel" :spec spec}
                       {:command :record-outcome :job "t1" :outcome :asked :call {:id "c1" :question "Go?"}}
                       {:command :record-outcome :job "t2" :outcome :asked :call {:id "c2" :question "Go?"}}
                       {:command :raise-operator-ask :ask "a1" :binds ["t1" "t2"] :content ready}))
        [s2 events] (d/step s {:command :hold-unit :unit "brian"})]
    (is (= [{:event :unit-held :unit "brian"}] (remove #(#{:job-accounted :jobs-settled} (:event %)) events))
        "the event records the input alone")
    (is (= ["t1"] (keep #(when (= :job-accounted (:event %)) (:job %)) events))
        "a Job with no machine — a legacy turn's — the hold ends is accounted its one row")
    (is (= :cancelled (get-in s2 [:jobs "t1" :status])))
    (is (= :takeover (get-in s2 [:jobs "t1" :ended-by])))
    (is (= :withdrawn (get-in s2 [:operator-asks "a1" :status])))
    (is (= {:refused :taken-over} (get-in s2 [:jobs "t2" :resolution]))
        "the sibling's call is resolved with a refusal, and the sibling runs on")
    (is (= :resolved (get-in s2 [:jobs "t2" :status])))
    (is (= :unit-held (refusal s2 {:command :start-job :job "t3" :unit "brian" :spec spec})))
    (is (= :job-not-running (refusal s2 {:command :record-outcome :job "t1" :outcome :completed}))
        "a late report from the cancelled job is discarded")
    (is (empty? (d/violations s2)))))

(deftest unknowns-stop-a-unit-until-settled
  (let [[s] (run (conj two-units {:command :record-unknown :unit "brian" :key "push-1"}))]
    (is (= :unit-has-unknowns (refusal s {:command :start-job :job "t1" :unit "brian" :spec spec})))
    (let [[s2] (d/step s {:command :settle-unknown :unit "brian" :key "push-1" :how :observed})]
      (is (nil? (refusal s2 {:command :start-job :job "t1" :unit "brian" :spec spec}))))))

(deftest landings-follow-the-order
  (let [[s] (run (conj two-units {:command :set-landing-order :pairs [["babel" "brian"]]}))]
    (is (= {:reason :lands-after-unmerged :unit "brian" :waits-on ["babel"]}
           (nth (d/step s {:command :begin-landing :unit "brian"}) 2))
        "the refusal names the unit it waits on")
    (is (= :units-not-landed (refusal s {:command :close-workstream})))
    (let [[s2] (run (into (vec two-units)
                          [{:command :set-landing-order :pairs [["babel" "brian"]]}
                           {:command :record-merge :unit "babel"}
                           {:command :begin-landing :unit "brian"}
                           {:command :record-merge :unit "brian"}
                           {:command :close-workstream}]))]
      (is (:closed? s2)))
    (is (= :order-has-a-cycle
           (refusal s {:command :set-landing-order :pairs [["babel" "brian"] ["brian" "babel"]]})))))

(deftest a-close-says-what-it-is-for-from-its-own-commit
  (let [[s] (run [{:command :open-unit :unit "u" :project "p" :goal "g" :session-cwd "/w"}
                  {:command :start-job :job "k" :unit nil :spec {:instructions "x"}}
                  {:command :record-merge :unit "u"}
                  {:command :close-workstream :outcome :between-phases}])
        [s2]  (d/step s {:command :record-outcome :job "k" :outcome :asked
                         :call {:id "c" :question "Healthy?"}})]
    (is (= :between-phases (:closed-as s)))
    (is (= :asked (get-in s2 [:jobs "k" :status])) "asked before the ledger's entry, it still waits on the person")
    (is (= :close-outcome-is-a-keyword
           (:reason (nth (d/step d/empty-state {:command :close-workstream :outcome "done"}) 2))))))

(deftest a-session-lost-between-phases-comes-back-for-the-answer
  ;; [a-question-between-phases-reaches-the-person] the answer resumes the job, which needs its session
  (let [at      {:now 9000}
        [s]     (run [{:command :open-unit :unit "u" :project "p" :goal "g" :session-cwd "/w"}
                      {:command :start-job :job "k" :unit "u" :spec spec}
                      {:command :record-merge :unit "u"}
                      {:command :close-workstream :outcome :between-phases}
                      {:command :record-outcome :job "k" :outcome :asked :call {:id "c" :question "Healthy?"}}
                      {:command :raise-operator-ask :ask "a" :binds ["k"] :content ready}])
        wants   (fn [st] (mapv (juxt :unit :want) (d/sessions-owed st)))
        [lost _ no] (d/step s {:command :record-session-lost :unit "u"})]
    (is (nil? no))
    (is (empty? (wants s)) "up, it stays up while the question waits")
    (is (= [["u" :up]] (wants lost)))
    (let [[up]    (d/step lost (merge at {:command :record-provision-outcome :unit "u" :attempt "u up 1" :want :up :outcome :done :cwd "/w"}))
          [ans _ r1] (d/step up (merge at {:command :answer-operator-ask :ask "a" :answer "yes"}))
          [on _ r2]  (d/step ans (merge at {:command :resume-job :job "k"}))]
      (is (= [nil nil] [r1 r2]))
      (is (= :running (get-in on [:jobs "k" :status])))
      (let [[over] (d/step on (merge at {:command :record-outcome :job "k" :outcome :completed}))]
        (is (= [["u" :destroyed]] (wants over)) "its job over, the session goes")))))

(deftest a-session-lost-after-a-reopen-comes-back-for-the-answer
  ;; [a-question-between-phases-reaches-the-person] the next phase opened before the answer came
  (let [at      {:now 9000}
        asked   [{:command :open-unit :unit "u" :project "p" :goal "g" :session-cwd "/w"}
                 {:command :start-job :job "k" :unit "u" :spec spec}
                 {:command :record-merge :unit "u"}
                 {:command :close-workstream :outcome :between-phases}
                 {:command :record-outcome :job "k" :outcome :asked :call {:id "c" :question "Healthy?"}}
                 {:command :raise-operator-ask :ask "a" :binds ["k"] :content ready}]
        [s]     (run (conj asked {:command :reopen-workstream}))
        wants   (fn [st] (mapv (juxt :unit :want) (d/sessions-owed st)))
        [lost]  (d/step s {:command :record-session-lost :unit "u"})]
    (is (empty? (wants s)) "up, it stays up while the question waits")
    (is (= [["u" :up]] (wants lost)))
    (let [[up]       (d/step lost (merge at {:command :record-provision-outcome :unit "u" :attempt "u up 1" :want :up :outcome :done :cwd "/w"}))
          [ans _ r1] (d/step up (merge at {:command :answer-operator-ask :ask "a" :answer "yes"}))
          [on _ r2]  (d/step ans (merge at {:command :resume-job :job "k"}))
          [over]     (d/step on (merge at {:command :record-outcome :job "k" :outcome :completed}))]
      (is (= [nil nil] [r1 r2]))
      (is (= :running (get-in on [:jobs "k" :status])))
      (is (= [["u" :stopped]] (wants over)) "its job over, the session is stopped again"))
    (testing "closed for good, or dismissed, nothing brings it back"
      (doseq [outcome [:done :dismissed]]
        (let [[ended _ r] (d/step lost {:command :close-workstream :outcome outcome})]
          (is (nil? r))
          (is (= :cancelled (get-in ended [:jobs "k" :status])))
          (is (= :destroyed (d/session-want ended (get-in ended [:units "u"]))))
          (is (empty? (wants ended)) "it was lost, so there is nothing to destroy"))))))

(deftest a-spend-naming-its-giver-takes-no-one-elses-grant
  (let [[s] (run [{:command :give-grant :grant :merge :by "person"}])]
    (is (= :granted-by-another (refusal s {:command :spend-grant :grant :merge :by "nido"})))
    (is (nil? (refusal s {:command :spend-grant :grant :merge :by "person"})))
    (is (nil? (refusal s {:command :spend-grant :grant :merge})) "one naming none spends it whoever gave it")))

(deftest a-close-settles-what-waits-on-the-person
  (let [asked  (fn [job call] {:command :record-outcome :job job :outcome :asked :call {:id call :question "Go?"}})
        merged (conj two-units
                     {:command :start-job :job "t1" :unit "brian" :spec spec}
                     {:command :start-job :job "t2" :unit "babel" :spec spec}
                     (asked "t1" "c1") (asked "t2" "c2")
                     {:command :record-merge :unit "brian"}
                     {:command :record-merge :unit "babel"})
        settled? (fn [s] (and (empty? (d/awaiting-person s)) (empty? (d/violations s))
                              (not-any? #(or (:call %) (#{:asked :resolved} (:status %))) (vals (:jobs s)))))]
    (testing "an open ask is withdrawn and the job it binds cancelled, never resumed"
      (let [[s] (run (conj merged {:command :raise-operator-ask :ask "a1" :binds ["t1" "t2"] :content ready}))
            [s2 events r] (d/step s {:command :close-workstream})]
        (is (nil? r))
        (is (:closed? s2))
        (is (settled? s2))
        (is (= :withdrawn (get-in s2 [:operator-asks "a1" :status])))
        (is (= #{:cancelled} (set (map #(get-in s2 [:jobs % :status]) ["t1" "t2"]))))
        (is (= 1 (count (filter #(= :operator-ask-withdrawn (:event %)) events))))
        (is (not-any? #(= :ask-answered (:kind %)) (vals (:inbox s2))) "no word of the person's is made up")
        (is (= :workstream-closed (refusal s2 {:command :close-workstream})) "a second close has nothing left")))
    (testing "a call no ask had put to the person yet, and one settled but not resumed, end too"
      (let [[s] (run (conj merged {:command :answer-call :job "t1" :answer "yes"}))
            [s2] (d/step s {:command :close-workstream})]
        (is (= [:resolved :asked] (map #(get-in s [:jobs % :status]) ["t1" "t2"])))
        (is (settled? s2))))
    (testing "a stop ask lifts the stop with it, so a reopened workstream's conductor can be woken"
      (let [[s] (run [{:command :raise-conductor-stop :ask "s" :content ready} {:command :close-workstream}
                      {:command :reopen-workstream}])]
        (is (settled? s))
        (is (not (:conductor-stopped? s)))))
    (testing "nobody but the person settles a stop ask, and their withdrawal lifts the stop"
      (let [[s]  (run [{:command :raise-conductor-stop :ask "s" :content ready}])
            gone {:command :withdraw-operator-ask :ask "s" :reason "no longer needed"}]
        (is (= :stop-is-the-persons-to-settle (refusal s gone)))
        (is (= :stop-is-the-persons-to-settle (refusal s {:command :answer-operator-ask :ask "s" :answer "Wake it"})))
        (is (:conductor-stopped? s))
        (is (not (:conductor-stopped? (first (d/step s (assoc gone :by :person))))))
        (is (not (:conductor-stopped? (first (d/step s {:command :answer-operator-ask :ask "s" :answer "Wake it" :by :person})))))))
    (testing "a conductor turn that asks once its workstream is closed ends there"
      (let [[s] (run [{:command :start-job :job "k1" :unit nil :spec spec} {:command :close-workstream} (asked "k1" "c")])]
        (is (= :cancelled (get-in s [:jobs "k1" :status])))
        (is (= {:reason :asked-on-a-closed-workstream :asked {:id "c" :question "Go?"}} (get-in s [:jobs "k1" :detail]))
            "what it asked is kept in its outcome")
        (is (settled? s))))
    (testing "what an ended job had asked is kept in its outcome too"
      (let [[s] (run (conj merged {:command :close-workstream}))]
        (is (= {:reason :workstream-closed :asked {:id "c1" :question "Go?"}} (get-in s [:jobs "t1" :detail])))))
    (testing "one closed before a close settled its asks is settled by closing it again"
      (let [[s]  (run (conj merged {:command :raise-operator-ask :ask "a1" :binds ["t1" "t2"] :content ready}))
            old  (d/evolve s {:event :workstream-closed})
            [s2 events r] (d/step old {:command :close-workstream})]
        (is (nil? r))
        (is (settled? s2))
        (is (not-any? #(= :workstream-closed (:event %)) events) "it is not closed twice")
        (is (= :workstream-closed (refusal s2 {:command :close-workstream})))))
    (testing "a close refused over an open unit settles nothing"
      (let [[s] (run (conj two-units {:command :start-job :job "t1" :unit "brian" :spec spec} (asked "t1" "c1")
                           {:command :raise-operator-ask :ask "a1" :binds ["t1"] :content ready}))]
        (is (= :units-not-landed (refusal s {:command :close-workstream})))))))

(deftest a-close-of-what-is-finished-is-refused-over-work-under-way
  ;; [a-close-of-what-is-finished-ends-no-work]
  (let [close     (fn [outcome] {:command :close-workstream :stop? true :when-finished? true :outcome outcome})
        [running] (run (conj two-units {:command :start-job :job "k1" :unit nil :spec spec}))
        [asking]  (run (conj two-units
                             {:command :start-job :job "t2" :unit "babel" :spec spec}
                             {:command :record-outcome :job "t2" :outcome :asked :call {:id "c2" :question "Go?"}}
                             {:command :raise-operator-ask :ask "a1" :binds ["t2"] :concerns "babel" :content ready}))
        [idle]    (run two-units)]
    (doseq [outcome [:done :between-phases]]
      (is (= :work-to-finish (refusal running (close outcome))) "a job that runs is never ended by it"))
    (testing "a cancelled job holds it until its process has ended"
      (let [[held] (run (conj two-units {:command :start-job :job "t1" :unit "brian" :spec spec}
                              {:command :hold-unit :unit "brian"}))
            [gone] (d/step held {:command :record-outcome :job "t1" :attempt 1 :outcome :completed})]
        (is (= :cancelled (get-in held [:jobs "t1" :status])))
        (is (= :work-to-finish (refusal held (close :done))))
        (is (nil? (refusal gone (close :done))))))
    (is (= :work-to-finish (refusal asking (close :between-phases))) "between phases a question holds it")
    (is (nil? (refusal asking (close :done))) "any other close withdraws the question")
    (let [[closed _ r] (d/step idle (close :done))]
      (is (= [nil true] [r (:closed? closed)]) "open units alone do not hold it")
      (is (= :workstream-closed (refusal closed (close :done)))))))

(deftest a-close-told-to-stop-ends-what-runs-in-one-commit
  (let [at    {:now 100}
        [s]   (run (conj two-units
                         {:command :start-job :job "t1" :unit "brian" :spec spec}
                         {:command :start-job :job "k1" :unit nil :spec spec}
                         {:command :start-job :job "t2" :unit "babel" :spec spec}
                         {:command :record-outcome :job "t2" :outcome :asked :call {:id "c2" :question "Go?"}}
                         {:command :raise-operator-ask :ask "a1" :binds ["t2"] :concerns "babel" :content ready}))
        [s2 _ r] (d/step s (merge at {:command :close-workstream :stop? true}))]
    (is (= :units-not-landed (refusal s {:command :close-workstream})) "a close told nothing is refused over them")
    (is (nil? r))
    (is (:closed? s2))
    (is (empty? (d/violations s2)))
    (is (= #{:cancelled} (set (map :status (vals (:jobs s2))))))
    (is (= #{:retracted} (set (map :status (vals (:units s2))))))
    (is (empty? (d/awaiting-person s2)))
    (testing "a turn that ran is a store cancel: its process is still to end, and its late report changes nothing"
      (doseq [j ["t1" "k1"] :let [t (get-in s2 [:jobs j])]]
        (is (d/attempt-awaited? t) j)
        (is (:ended-by t) (str j ": the runner ends it"))
        (let [[s3 _ r] (d/step s2 {:command :record-outcome :job j :attempt 1 :outcome :completed})]
          (is (nil? r))
          (is (= :cancelled (get-in s3 [:jobs j :status])))
          (is (not (d/attempt-awaited? (get-in s3 [:jobs j])))))))
    (testing "on a workstream closed already, a plain close settles what waits, and one told to stop stops what runs too"
      (let [closed   (reduce d/evolve s [{:event :unit-merged :unit "brian"} {:event :unit-merged :unit "babel"}
                                         {:event :workstream-closed :outcome :between-phases}])
            [s3 _ r] (d/step closed (merge at {:command :close-workstream}))
            [s4 es r2] (d/step s3 (merge at {:command :close-workstream :stop? true :outcome :dismissed}))]
        (is (= [nil nil] [r r2]))
        (is (empty? (d/awaiting-person s3)))
        (is (= {"t1" :running "k1" :running "t2" :cancelled} (update-vals (:jobs s3) :status)))
        (is (= :workstream-closed (refusal s3 {:command :close-workstream})) "nothing waits any more")
        (is (= {"t1" :cancelled "k1" :cancelled "t2" :cancelled} (update-vals (:jobs s4) :status)))
        (is (every? #(d/attempt-awaited? (get-in s4 [:jobs %])) ["t1" "k1"]) "the runner ends their processes")
        (is (not-any? #(= :workstream-closed (:event %)) es) "it is not closed twice")
        (is (= :workstream-closed (refusal s4 {:command :close-workstream :stop? true})) "nothing runs any more")))
    (is (= :workstream-not-closed (refusal s {:command :close-workstream :settle-only? true}))
        "one told only to settle never closes an open workstream")))

;; ── generated command sequences ──────────────────────────────────────────────

(def ^:private units ["u1" "u2"])
(def ^:private turn-ids (mapv #(str "t" %) (range 8)))
(def ^:private ask-ids ["a1" "a2" "a3"])

(def gen-command
  (let [unit  (gen/elements units)
        mturn (gen/elements turn-ids)
        ask   (gen/elements ask-ids)]
    (gen/one-of
     [(gen/fmap (fn [[t u]] (cond-> {:command :start-job :job t :unit u :spec spec}
                               (nil? u) (assoc :hears :whole-inbox)))
                (gen/tuple mturn (gen/one-of [unit (gen/return nil)])))
      ;; An ask's call is well-formed (`ready`) most of the time, so asked → answered → resumed is
      ;; reached; a bare call now and then keeps the :ask-malformed failure in reach too.
      (gen/fmap (fn [[t o r u? formed?]]
                  (cond-> {:command :record-outcome :job t :outcome o
                           :call (cond->> {:id (str "c-" t)} formed? (merge ready))}
                    r  (assoc :attempt r)
                    u? (assoc :actions-unknown? true)))
                (gen/tuple mturn (gen/elements [:asked :completed :failed :cancelled])
                           (gen/elements [nil 1 2]) gen/boolean
                           (gen/frequency [[4 (gen/return true)] [1 (gen/return false)]])))
      (gen/fmap (fn [t] {:command :answer-call :job t :answer "a"}) mturn)
      (gen/fmap (fn [t] {:command :resume-job :job t}) mturn)
      (gen/fmap (fn [t] {:command :return-call :job t :instructions "i"}) mturn)
      (gen/fmap (fn [[a ts c]] {:command :raise-operator-ask :ask a :binds (vec (distinct ts))
                                :concerns c :content ready})
                (gen/tuple ask (gen/vector mturn 1 2) (gen/one-of [unit (gen/return nil)])))
      (gen/fmap (fn [a] {:command :answer-operator-ask :ask a :answer "x"}) ask)
      (gen/fmap (fn [a] {:command :withdraw-operator-ask :ask a :reason "r"}) ask)
      (gen/fmap (fn [u] {:command :hold-unit :unit u}) unit)
      (gen/fmap (fn [u] {:command :release-unit :unit u}) unit)
      (gen/fmap (fn [u] {:command :record-unknown :unit u :key "k"}) unit)
      (gen/fmap (fn [u] {:command :settle-unknown :unit u :key "k" :how :observed}) unit)
      (gen/fmap (fn [p] {:command :set-landing-order :pairs [p]}) (gen/elements [["u1" "u2"] ["u2" "u1"]]))
      (gen/fmap (fn [u] {:command :begin-landing :unit u}) unit)
      (gen/fmap (fn [u] {:command :record-merge :unit u}) unit)
      (gen/return {:command :close-workstream})
      (gen/return {:command :reopen-workstream})
      (gen/fmap (fn [u] {:command :open-unit :unit u :project u :goal "g"}) unit)
      (gen/fmap (fn [[u w o g n]] (cond-> {:command :record-provision-outcome :unit u :attempt (str "p-" u) :want w
                                           :outcome o}
                                     (and (= :done o) (= :up w)) (assoc :cwd "/w")
                                     g (assoc :gave-up? true)
                                     (and n (= :up w)) (assoc :session-name n)))
                (gen/tuple unit (gen/elements [:up :stopped :destroyed]) (gen/elements [:done :failed :refused])
                           (gen/frequency [[4 (gen/return false)] [1 (gen/return true)]])
                           (gen/elements [nil "s1" "s2"])))
      (gen/fmap (fn [q] {:command :bind-recipe :binding {:qa q :landing :pr-auto}}) (gen/elements [nil :browser]))
      (gen/fmap (fn [[u n]] {:command :retry-provision :unit u :now n}) (gen/tuple unit (gen/choose 0 200)))
      (gen/fmap (fn [[u st by n]] {:command :set-watch :on {:kind :session :unit u :status st} :why "w" :by by :now n})
                (gen/tuple unit (gen/elements [:ready :failed]) (gen/elements [:conductor :person]) (gen/choose 0 200)))
      (gen/fmap (fn [[n l]] {:command :set-watch :on {:kind :review-claim-free} :why "w" :by :conductor :now n :lapse-ms l})
                (gen/tuple (gen/choose 0 200) (gen/elements [nil 50 (* 8 24 60 60 1000)])))
      (gen/fmap (fn [w] {:command :withdraw-watch :watch w}) (gen/elements ["w1" "w2" "w3"]))
      (gen/fmap (fn [[w h n]] {:command :fire-watch :watch w :how h :now n})
                (gen/tuple (gen/elements ["w1" "w2" "w3"]) (gen/elements [:fired :lapsed]) (gen/choose 0 100000000)))
      (gen/fmap (fn [g] {:command :give-grant :grant g :by "p"}) (gen/elements [:merge :intent]))
      (gen/fmap (fn [g] {:command :spend-grant :grant g}) (gen/elements [:merge :intent]))
      (gen/fmap (fn [m] {:command :post-chat :message m :text "hi"}) (gen/elements ["m1" "m2"]))
      (gen/fmap (fn [n] {:command :post-notice :notice n :text "census"}) (gen/elements ["n1" "n2" "m1"]))
      (gen/fmap (fn [[m t]] {:command :reply-chat :message m :text "yo" :job t}) (gen/tuple (gen/elements ["r1" "r2"]) mturn))
      (gen/return {:command :hand-over :summary "s"})
      (gen/fmap (fn [a] {:command :answer-operator-ask :ask a :answer "x" :by :person}) ask)
      (gen/fmap (fn [a] {:command :raise-conductor-stop :ask a :content ready}) ask)
      (gen/fmap (fn [[r k n]] {:command :take-review-claim :loop r :kind k :target nil :now n :lease-ms 50})
                (gen/tuple (gen/elements ["r1" "r2"]) (gen/elements [:diff-review :design-round]) (gen/choose 0 200)))
      (gen/fmap (fn [[r n]] {:command :renew-review-claim :loop r :now n :lease-ms 50})
                (gen/tuple (gen/elements ["r1" "r2"]) (gen/choose 0 200)))
      (gen/fmap (fn [r] {:command :release-review-claim :loop r}) (gen/elements ["r1" "r2"]))
      (gen/fmap (fn [[p c n h]] {:command :note-main-moved :project p :commit c :observed-at n :holding h})
                (gen/tuple (gen/elements ["u1" "u2"]) (gen/elements ["c1" "c2" "c3"]) (gen/choose 0 50)
                           (gen/vector unit 0 2)))
      (gen/fmap (fn [[d n s]] (merge {:command :note-claim-on-main :design d :looked-at n :main "c1"} s))
                (gen/tuple (gen/choose 1 3) (gen/choose 0 50)
                           (gen/elements [{:standing :missing} {:standing :unread :why "w"} {:standing :several :commits ["a" "b"]}
                                          {:standing :landed :commits ["a"] :generics [{:says "s" :held-by "h"}]}])))
      (gen/fmap (fn [[u c]] {:command :record-rebase :unit u :onto c :at "t"})
                (gen/tuple unit (gen/elements ["c1" "c2" "c3"])))
      (gen/fmap (fn [[u c]] {:command :record-rebase-failed :unit u :onto c :at "t" :reason "checks failed"})
                (gen/tuple unit (gen/elements ["c1" "c2" "c3"])))
      ;; the Job machine's own moves, so a transition it refuses shows as :status and machine
      ;; disagreeing [status-agrees-with-machine]
      (gen/fmap (fn [[c t]] {:command c :job t})
                (gen/tuple (gen/elements [:admit-job :starve-job :unadmit-job]) mturn))
      (gen/fmap (fn [[t k]] {:command :expire-job :job t :clock k})
                (gen/tuple mturn (gen/elements [:budget :start-to-close :schedule-to-start])))
      (gen/fmap (fn [[t n]] {:command :record-attempt :job t :attempt n :enclosure (str "enc-" t)})
                (gen/tuple mturn (gen/elements [1 2])))
      (gen/fmap (fn [[t u c]] {:command :start-job :job t :unit u
                               :spec {:executor :command :job-type :core-rebase :argv ["step"] :cwd "/w" :rebase-onto c}})
                (gen/tuple mturn unit (gen/elements ["c1" "c2" "c3"])))
      (gen/fmap (fn [[t o c]] {:command :record-outcome :job t :outcome :completed
                               :output (merge {:outcome o :onto c}
                                              (case o :rebased {:from "c0"} :conflicted {:paths ["a"]} {:words "w"}))})
                (gen/tuple mturn (gen/elements [:rebased :conflicted :occupied :failed]) (gen/elements ["c1" "c2" "c3"])))
      ;; control's lease is stamped by `resolve-command`, as the writer stamps it
      (gen/fmap (fn [[r u n]] {:command :lapse-review-claim :loop r :until u :now n})
                (gen/tuple (gen/elements ["r1" "r2"]) (gen/one-of [(gen/return :held) (gen/choose 0 250)])
                           (gen/choose 0 300)))])))

;; `gen-command` is single commands from fixed pools, kept for the store's property
;; (`nido.core.store-test`), which commits them through the log. The property that holds the
;; core to its invariants over generated workstreams is `nido.domain.model-test`: it draws
;; actions from the declared domain (`nido.domain.model`) and checks admission, effects
;; and invariants of every step.

(deftest an-outcome-names-its-run-and-an-unknown-run-stops-the-unit
  (let [[s] (run [{:command :open-unit :unit "u" :project "p" :goal "g" :session-cwd "/w"}
                  {:command :start-job :job "t" :unit "u" :spec spec}
                  {:command :record-outcome :job "t" :attempt 1 :outcome :asked :call {:id "c" :question "Go?"}}
                  {:command :answer-call :job "t" :answer "yes"}
                  {:command :resume-job :job "t"}])]
    (is (= 2 (get-in s [:jobs "t" :attempt])) "a resumption is the job's next run")
    (is (= :stale-attempt (refusal s {:command :record-outcome :job "t" :attempt 1 :outcome :completed}))
        "a report from the earlier run is refused")
    (let [[s2] (d/step s {:command :record-outcome :job "t" :attempt 2 :outcome :failed
                          :detail {:reason :ended-without-outcome} :actions-unknown? true})]
      (is (= #{(d/attempt-unknown-key "t" 2)} (get-in s2 [:units "u" :unknowns])))
      (is (= :unit-has-unknowns (refusal s2 {:command :start-job :job "t2" :unit "u" :spec spec}))
          "nothing proceeds on the unit until what the run did is settled"))))

(deftest the-conductor-hears-each-outcome-once
  (let [[s] (run [{:command :open-unit :unit "u" :project "p" :goal "g" :session-cwd "/w"}
                  {:command :start-job :job "t" :unit "u" :spec spec}
                  {:command :record-outcome :job "t" :outcome :completed}])
        ;; Its session coming up with nothing to run put a :unit-ready before it.
        item (some (fn [[id i]] (when (= :job-ended (:kind i)) id)) (:inbox s))
        all  (vec (keys (:inbox s)))]
    (is (= {:id item :kind :job-ended :unit "u" :job "t" :attempt 1 :outcome :completed} (get-in s [:inbox item])))
    (is (= :only-the-conductor-hears (refusal s {:command :start-job :job "x" :unit "u" :spec spec :hears [item]})))
    (let [[s2] (d/step s {:command :start-job :job "k1" :unit nil :spec spec :hears all})]
      (is (empty? (:inbox s2)) "hearing takes the item out")
      (is (= :not-in-inbox (refusal (assoc-in s2 [:jobs "k1" :status] :completed)
                                    {:command :start-job :job "k2" :unit nil :spec spec :hears [item]}))
          "so no other conductor job hears it again")
      (testing "a conductor job that fails puts back what it heard"
        (let [[s3] (d/step s2 {:command :record-outcome :job "k1" :outcome :failed})]
          (is (contains? (:inbox s3) item))
          (is (= 1 (:conductor-failures s3)))))
      (testing "a cancelled one puts it back too, and counts toward no stop"
        (let [[s3] (d/step s2 {:command :record-outcome :job "k1" :outcome :cancelled})]
          (is (contains? (:inbox s3) item))
          (is (zero? (:conductor-failures s3)))))
      (testing "one that completes has disposed of it"
        (let [[s3] (d/step s2 {:command :record-outcome :job "k1" :outcome :completed})]
          (is (empty? (:inbox s3)))
          (is (zero? (:conductor-failures s3))))))
    (testing "a hold's cancellation, a release and a merge reach it too"
      (let [[s2] (run [{:command :open-unit :unit "u" :project "p" :goal "g" :session-cwd "/w"}
                       {:command :start-job :job "t" :unit "u" :spec spec}
                       {:command :hold-unit :unit "u"}
                       {:command :release-unit :unit "u"}
                       {:command :record-merge :unit "u"}])]
        (is (= [[:job-ended :cancelled] [:unit-released nil] [:unit-merged nil]]
               (map (juxt :kind :outcome) (remove #(= :unit-ready (:kind %)) (sort-by :id (vals (:inbox s2)))))))))))

(deftest an-ask-halts-every-unit-it-concerns-in-its-own-commit
  (let [[s] (run [{:command :open-unit :unit "x" :project "p" :goal "g" :session-cwd "/w"}
                  {:command :open-unit :unit "y" :project "p" :goal "g" :session-cwd "/w"}
                  {:command :start-job :job "tx" :unit "x" :spec spec}
                  {:command :start-job :job "ty" :unit "y" :spec spec}
                  {:command :record-outcome :job "ty" :outcome :asked :call {:id "c" :question "Go?"}}])]
    (testing "an ask naming x cancels x's running job"
      (let [[s2] (d/step s {:command :raise-operator-ask :ask "a" :binds ["ty"] :concerns "x" :content ready})]
        (is (= {:status :cancelled :ended-by :concerned-ask} (select-keys (get-in s2 [:jobs "tx"]) [:status :ended-by])))
        (is (some #(and (= "tx" (:job %)) (= :cancelled (:outcome %))) (vals (:inbox s2))) "and the conductor hears it")
        (is (empty? (d/violations s2)))))
    (testing "an ask naming no unit concerns every unit"
      (let [[s2] (d/step s {:command :raise-operator-ask :ask "a" :binds ["ty"] :concerns nil :content ready})]
        (is (= :cancelled (get-in s2 [:jobs "tx" :status])))
        (let [s3 (steps s2 [{:command :open-unit :unit "z" :project "p" :goal "g" :session-cwd "/w"}])]
          (is (= :unit-has-open-operator-ask (refusal s3 {:command :start-job :job "tz" :unit "z" :spec spec}))
              "a unit opened while it is open is held still too"))))))

(def ^:private id* {:project :nido :external-refs [] :created-at "2026-11-23T00:00:00Z"})
(defn- row* [kind] {:kind kind :at "t" :ext "edn"})

(deftest a-ledger-is-appended-after-the-seq-its-author-read
  (let [[s events] (run [{:command :create-workstream :identity id*}
                         {:command :append-entry :after 0 :row (row* :intent) :content "{:format :intent}"}
                         {:command :append-entry :after 1 :row (row* :note) :content "n"}])]
    (is (= [1 2] (map :seq (:ledger s))) "the domain numbers each entry past the one it was read after")
    (is (= "n" (:content (last events))) "the content is the event's, never the state's")
    (is (not-any? #(contains? % :content) (:ledger s)))
    (is (= {:reason :stale :latest 2}
           (nth (d/step s {:command :append-entry :after 1 :row (row* :note) :content "late"}) 2))
        "an append made against a ledger that has moved since is refused")
    (is (= s (d/fold events)))))

(deftest a-ledger-belongs-to-a-workstream-the-core-holds
  (is (= :no-such-workstream (refusal d/empty-state {:command :append-entry :after 0 :row (row* :note) :content "x"})))
  (is (= :no-such-workstream (refusal d/empty-state {:command :revise-identity :changes {:facets {:a 1}}})))
  (let [[s] (run [{:command :create-workstream :identity id*}])]
    (is (= :workstream-exists (refusal s {:command :create-workstream :identity id*})))
    (is (= :identity-not-revisable (refusal s {:command :revise-identity :changes {:project :brian}})))
    (let [[s2] (d/step s {:command :revise-identity :changes {:facets {:a 1} :title {:text "t" :basis "b"}}})
          [s3] (d/step s2 {:command :revise-identity :changes {:title nil}})]
      (is (= {:a 1} (get-in s3 [:identity :facets])))
      (is (not (contains? (:identity s3) :title)) "a nil change removes the key"))
    (testing "a discarded workstream is found by nothing and created again by nothing"
      (let [[s2] (d/step s {:command :discard-workstream})]
        (is (= :workstream-exists (refusal s2 {:command :create-workstream :identity id*})))
        (is (= :no-such-workstream (refusal s2 {:command :append-entry :after 0 :row (row* :note) :content "x"})))))
    (testing "an open unit holds it; a retracted one does not, and its session is then wanted destroyed"
      (let [[s2] (d/step s {:command :open-unit :unit "u" :project "nido" :goal "g"})
            _    (is (= :work-in-flight (refusal s2 {:command :discard-workstream})))
            [s3] (d/step s2 {:command :retract-unit-goal :unit "u"})
            [s4 _ r] (d/step s3 {:command :discard-workstream})]
        (is (nil? r))
        (is (= :destroyed (d/session-want s4 (get-in s4 [:units "u"]))))))
    (testing "nor is one with a job running discarded"
      (let [s2 (steps s [{:command :open-unit :unit "u" :project "nido" :goal "g" :session-cwd "/w"}])
            [s3 _ r] (d/step s2 {:command :start-job :job "t" :unit "u" :spec {:executor :fake :instructions "i"}})]
        (is (nil? r) "the job starts")
        (is (= :work-in-flight (refusal s3 {:command :discard-workstream})))))))

(deftest a-hold-for-waiting-work-only-never-cancels-work-that-began
  (let [hold    {:command :hold-unit :unit "u" :waiting-only? true}
        waiting (steps d/empty-state [{:command :open-unit :unit "u" :project "nido" :goal "g" :session-cwd "/w"}
                                  {:command :start-job :job "t" :unit "u" :now 100
                                   :spec {:executor :fake :instructions "i"}}])
        [began] (d/step waiting {:command :admit-job :job "t" :now 110})]
    (testing "a job never admitted is cancelled"
      (is (= :cancelled (get-in (first (d/step waiting hold)) [:jobs "t" :status]))))
    (testing "one admitted since its holder read it is left running, and the hold refused"
      (is (= :unit-has-active-job (refusal began hold))))
    (testing "the person's own hold still cancels it"
      (is (= :cancelled (get-in (first (d/step began (dissoc hold :waiting-only?))) [:jobs "t" :status]))))))

(deftest the-events-the-retired-import-committed-still-fold
  (let [events [{:event :workstream-created :identity id* :imported true}
                {:event :entry-appended :row {:kind :intent :seq 1 :at "a" :ext "edn" :session "s"} :content "{}"}
                {:event :entry-appended :row {:kind :note :seq 3 :at "b" :ext "md"} :content "gap kept"}]
        s (d/fold events)]
    (is (= id* (:identity s)) "the imported mark is not read")
    (is (= [1 3] (map :seq (:ledger s))) "the seqs they were written under, gaps and all")
    (is (= 3 (d/latest-seq s)))
    (is (= :unknown-command (refusal s {:command :import-ledger :identity id* :entries []}))
        "no command imports a ledger any more")))

(deftest a-lapse-delivered-once-the-condition-holds-is-a-fire
  (let [[s] (run [{:command :open-unit :unit "u" :project "nido" :goal "g"}
                  {:command :set-watch :on {:kind :time :at 100} :why "w" :by :conductor :now 0 :lapse-ms 50}])
        lapse (fn [now] (:events (d/decide s {:command :fire-watch :watch "w1" :how :lapsed :now now})))]
    (is (= [{:event :watch-fired :watch "w1" :how :lapsed}] (lapse 60)) "its moment has not come")
    (is (= [{:event :watch-fired :watch "w1" :how :fired :observed {:time 100}}] (lapse 100)))
    (is (= :watch-not-lapsed (refusal s {:command :fire-watch :watch "w1" :how :lapsed :now 49})))))

(def ^:private digest-a (apply str (repeat 64 "a")))

(deftest a-chat-message-names-its-images-by-digest
  (let [img digest-a
        [s] (run [{:command :post-chat :message "m1" :text "see this" :images [img]}])]
    (is (= [img] (:images (first (:chat s)))))
    (is (= [img] (:images (first (vals (:inbox s))))) "the conductor hears the images with the words"))
  (testing "a message without images folds as it always did"
    (let [[s] (run [{:command :post-chat :message "m1" :text "hi"}])]
      (is (= {:id "m1" :from :person :text "hi"} (first (:chat s))))
      (is (not (contains? (first (vals (:inbox s))) :images)))))
  (testing "an image is named, never carried, and a message carries at most four"
    (is (= :image-malformed (refusal d/empty-state {:command :post-chat :message "m" :text "x"
                                                    :images [{:digest digest-a :mime "image/png" :data "AAAA"}]}))
        "not even its media type")
    (is (= :image-malformed (refusal d/empty-state {:command :post-chat :message "m" :text "x"
                                                    :images ["nope"]})))
    (is (= :too-many-images (refusal d/empty-state {:command :post-chat :message "m" :text "x"
                                                    :images (repeat 5 digest-a)})))))

(deftest the-recipe-holds-code-until-a-design-stands-cleared
  (let [append (fn [s kind] (first (d/step s {:command :append-entry :after (d/latest-seq s)
                                                :row (row* kind) :content "{}"})))
        ledger (fn [& kinds] (reduce append (first (run [{:command :create-workstream :identity id*}
                                                          {:command :open-unit :unit "u" :project "brian"
                                                           :goal "g" :session-cwd "/w"}]))
                                     kinds))
        started (fn [s] (get-in (first (d/step s {:command :start-job :job "t" :unit "u" :spec spec}))
                                [:jobs "t" :spec]))]
    (testing "a workstream the recipe does not run on changes code freely"
      (is (nil? (d/code-held (ledger :ticket))))
      (is (nil? (:read-only? (started (ledger :ticket))))))
    (testing "running it, nothing may change code before a design stands cleared"
      (doseq [s [(ledger :activated) (ledger :activated :intent :baseline :design)
                 (ledger :activated :design :design-cleared :design)
                 (ledger :activated :design :design-cleared :retraction)]]
        (is (= :design-not-cleared (d/code-held s)) (pr-str (map :kind (:ledger s))))
        (let [sp (started s)]
          (is (:read-only? sp) "the job starts read-only, whatever the command said")
          (is (re-find #"may not change code" (:instructions sp)))
          (is (re-find #"do the thing$" (:instructions sp)) "and keeps its own instructions"))))
    (testing "a cleared design frees it, and so does taking the recipe off"
      (is (nil? (d/code-held (ledger :activated :intent :baseline :design :design-cleared))))
      (is (nil? (d/code-held (ledger :activated :design :design-approved))))
      (is (nil? (d/code-held (ledger :activated :deactivated))))
      (is (nil? (:read-only? (started (ledger :activated :design :design-cleared))))))))

(deftest a-held-turn-may-write-its-declaration-dirs
  ;; A held unit job owes the design's half of the work, and /design has it write the declaration;
  ;; denied it, a canvas an amender broke waited on a person editing by hand. The dirs reach the
  ;; core only as the session verb's :up gave them, opaque.
  (let [append  (fn [s kind] (first (d/step s {:command :append-entry :after (d/latest-seq s)
                                                 :row (row* kind) :content "{}"})))
        up      (fn [outcome]
                  (first (run [{:command :create-workstream :identity id*}
                               {:command :open-unit :unit "u" :project "nido" :goal "g"}
                               (merge {:command :record-provision-outcome :unit "u" :attempt "p" :want :up
                                       :outcome :done :cwd "/w"}
                                      outcome)])))
        held    (fn [s] (reduce append s [:activated :design]))
        started (fn [s cmd-spec]
                  (get-in (first (d/step s {:command :start-job :job "t" :unit "u" :spec cmd-spec}))
                          [:jobs "t" :spec]))]
    (testing "a held job carries the dirs its session's :up recorded"
      (let [sp (started (held (up {:writable ["/w/canvas"]})) spec)]
        (is (:read-only? sp))
        (is (= ["/w/canvas"] (:writable sp)))
        (is (re-find #"may edit files under /w/canvas" (:instructions sp)))))
    (testing "a session that recorded none is held exactly as before"
      (let [sp (started (held (up {})) spec)]
        (is (:read-only? sp))
        (is (not (contains? sp :writable)))
        (is (not (re-find #"may edit files under" (:instructions sp))))))
    (testing "the command cannot widen it, and an unheld job needs none"
      (is (not (contains? (started (held (up {})) (assoc spec :writable ["/"])) :writable)))
      (is (not (contains? (started (reduce append (up {:writable ["/w/canvas"]})
                                           [:activated :design :design-cleared])
                                   spec)
                          :writable))))
    (testing "code-held still reads only the ledger: the dirs change nothing about whether it holds"
      (is (= :design-not-cleared (d/code-held (held (up {:writable ["/w/canvas"]}))))))
    (testing "only an :up that came up records them, and only as absolute paths"
      (let [opened (first (run [{:command :create-workstream :identity id*}
                                {:command :open-unit :unit "u" :project "nido" :goal "g"}]))]
        (is (= :writable-needs-absolute-paths
               (refusal opened {:command :record-provision-outcome :unit "u" :attempt "p" :want :up
                                :outcome :done :cwd "/w" :writable ["canvas"]})))
        (is (= :writable-only-from-an-up
               (refusal opened {:command :record-provision-outcome :unit "u" :attempt "p" :want :up
                                :outcome :failed :writable ["/w/canvas"]})))))))

(deftest a-unit-the-core-brings-up-with-nothing-to-run-wakes-the-conductor
  (let [up (fn [u] [{:command :record-provision-outcome :unit u :attempt (str "p-" u) :want :up :outcome :done
                     :cwd "/w"}])
        items (fn [s] (map (juxt :kind :unit) (vals (:inbox s))))]
    (testing "a person's promote opens a unit with no first job: once its session is up, the conductor hears it"
      (let [[s] (run (into [{:command :open-unit :unit "u" :project "p" :goal "g"}] (up "u")))]
        (is (= [[:unit-ready "u"]] (items s)))))
    (testing "a trigger's unit starts on its own first job, so the conductor is not woken for it"
      (let [[s] (run (into [{:command :open-unit :unit "u" :project "p" :goal "g"
                             :first-job {:spec spec}}] (up "u")))]
        (is (empty? (:inbox s)))))
    (testing "a provisioning recorded before the rule folds as it did: no item, no shifted inbox ids"
      (is (empty? (:inbox (d/fold [{:event :unit-opened :unit "u" :project "p" :goal "g"}
                                   {:event :provision-recorded :unit "u" :want :up :attempt "a" :outcome :done
                                    :cwd "/w"}])))))
    (testing "a unit is never given a session of its own: the core provisions every one (FU-803)"
      (is (= :session-cwd-not-accepted
             (refusal d/empty-state {:command :open-unit :unit "u" :project "p" :goal "g"
                                     :session-cwd "/home/me/Code/nido"})))
      (is (= {:status :ready :cwd "/w"}
             (get-in (d/fold [{:event :unit-opened :unit "u" :project "p" :goal "g" :session-cwd "/w"}])
                     [:units "u" :session]))
          "a unit already folded from an adopted :session-cwd keeps it"))))

(deftest what-the-core-is-doing-is-named-between-turns-too
  (let [after   (fn [cmds] (reduce (fn [s c] (let [[s2 _ r] (d/step s (resolve-command s c))]
                                                (when r (throw (ex-info "refused" {:c c :r r})))
                                                s2))
                                   d/empty-state (sessions/expand cmds)))
        kind    #(:kind (d/activity (after %)))
        open    {:command :open-unit :unit "u" :project "p" :goal "g"}
        ready   {:command :open-unit :unit "u" :project "p" :goal "g" :session-cwd "/w"}
        unit-t  {:command :start-job :job "t" :unit "u" :spec {:executor :fake :instructions "i"}}
        cond-t  {:command :start-job :job "c" :unit nil :spec {:executor :fake :instructions "i"}}
        asked   {:command :record-outcome :job "t" :attempt 1 :outcome :asked
                 :call {:id "k" :question "q?"}}
        ask     {:command :raise-operator-ask :ask "a" :binds #{"c"}
                 :content {:question "q?" :explored "x" :options [{:option "y" :consequence "That is what happens."} {:option "n" :consequence "That is what happens."}] :recommendation "y"}}]
    (is (nil? (d/activity d/empty-state)) "nothing opened: nothing doing")
    (is (= :starting (kind [open])) "a unit whose session is not up yet is starting")
    (is (= :deciding (kind [ready])) "a unit come up with nothing to run wakes the conductor")
    (is (nil? (kind [ready {:command :start-job :job "c0" :unit nil :hears :whole-inbox
                            :spec {:executor :fake :instructions "i"}}
                     {:command :record-outcome :job "c0" :attempt 1 :outcome :completed}]))
        "once it has heard so, a ready unit with nothing to run is idle")
    (is (= {:kind :working :job "t" :unit "u"} (d/activity (after [ready unit-t]))))
    (is (= :deciding (kind [ready unit-t asked])) "a unit's call waits on the conductor")
    (is (= :deciding (kind [ready cond-t])) "the conductor running")
    (is (= :deciding (kind [ready unit-t {:command :record-outcome :job "t" :attempt 1 :outcome :completed}]))
        "a job ended: the conductor is owed a wake to hear it")
    (is (= :asking (kind [ready cond-t {:command :record-outcome :job "c" :attempt 1 :outcome :asked
                                        :call {:id "k2" :question "q?"}}
                          ask]))
        "an ask awaiting the person outranks everything else")))

(deftest a-run-cancelled-by-an-ask-reads-stuck-beside-the-ask
  (let [[s] (run [{:command :open-unit :unit "x" :project "p" :goal "g" :session-cwd "/w"}
                  {:command :open-unit :unit "y" :project "p" :goal "g" :session-cwd "/w"}
                  {:command :start-job :job "tx" :unit "x" :spec spec}
                  {:command :start-job :job "ty" :unit "y" :spec spec}
                  {:command :record-outcome :job "ty" :outcome :asked :call {:id "c" :question "q?"}}
                  {:command :raise-operator-ask :ask "a" :binds ["ty"] :concerns "x" :content ready}
                  {:command :record-stuck :job "tx" :attempt 1 :reason :concerned-ask}])]
    (is (= :cancelled (get-in s [:jobs "tx" :status])))
    (is (= {:kind :asking :stuck {:job "tx" :unit "x"}} (d/activity s))
        "the ask outranks it, and carries the run that will not end")
    (let [[s2] (d/step s {:command :record-outcome :job "tx" :attempt 1 :outcome :cancelled})]
      (is (= {:kind :asking} (d/activity s2)) "until its exit is recorded"))))

(deftest a-run-that-will-not-end-reads-stuck-until-it-does
  (let [ready {:command :open-unit :unit "u" :project "p" :goal "g" :session-cwd "/w"}
        unit-t {:command :start-job :job "t" :unit "u" :spec {:executor :fake :instructions "i"}}
        stuck {:command :record-stuck :job "t" :attempt 1 :reason :settled}
        [s] (run [ready unit-t stuck])]
    (is (= {:kind :stuck :job "t" :unit "u"} (d/activity s)) "stuck, not working")
    (is (= {:attempt 1 :reason :settled} (get-in s [:jobs "t" :stuck])))
    (is (= {:job "t" :attempt 1 :reason :settled :unit "u"} (d/stuck-attempt s)))
    (is (= :already-stuck (refusal s stuck)) "reported once per run")
    (is (= :stale-attempt (refusal s (assoc stuck :attempt 2))))
    (testing "its outcome, once it ends, is recorded as any job's"
      (let [[s] (run [ready unit-t stuck {:command :record-outcome :job "t" :attempt 1 :outcome :completed}])]
        (is (= :completed (get-in s [:jobs "t" :status])))
        (is (= :deciding (:kind (d/activity s))))
        (is (= :job-not-running (refusal s stuck)))))
    (testing "a stuck run is still stuck once its workstream closes, until its exit clears it"
      (is (= {:kind :stuck :job "t" :unit "u"} (d/activity (assoc s :closed? true))))
      (let [[s] (run [ready unit-t stuck {:command :record-outcome :job "t" :attempt 1 :outcome :completed}])]
        (is (nil? (d/activity (assoc s :closed? true))))))
    (testing "every recorded outcome records its run's exit, so a job taken over after it asked awaits nothing"
      (let [[s] (run [ready unit-t {:command :record-outcome :job "t" :attempt 1 :outcome :asked
                                    :call {:id "k" :question "q?"}}
                      {:command :hold-unit :unit "u"}])]
        (is (= :cancelled (get-in s [:jobs "t" :status])))
        (is (= 1 (get-in s [:jobs "t" :exited])))
        (is (not (d/attempt-awaited? (get-in s [:jobs "t"]))))
        (is (= :job-not-running (refusal s stuck)) "nor can it be reported stuck")))
    (testing "a conductor job that will not end is stuck too"
      (let [[s] (run [ready {:command :start-job :job "c" :unit nil :spec {:executor :fake :instructions "i"}}
                      {:command :record-stuck :job "c" :attempt 1 :reason :deadline}])]
        (is (= {:kind :stuck :job "c"} (d/activity s)))))
    (testing "a run the store cancelled that will not end is stuck, and its exit clears it without reviving the job"
      (let [hold {:command :hold-unit :unit "u"}
            [s] (run [ready unit-t hold (assoc stuck :reason :takeover)])]
        (is (= {:attempt 1 :reason :takeover} (get-in s [:jobs "t" :stuck])))
        (is (= :stuck (:kind (d/activity s))))
        (let [[s] (run [ready unit-t hold (assoc stuck :reason :takeover)
                        {:command :record-outcome :job "t" :attempt 1 :outcome :cancelled}])]
          (is (= :cancelled (get-in s [:jobs "t" :status])))
          (is (= 1 (get-in s [:jobs "t" :exited])) "its exit is recorded")
          (is (nil? (d/stuck-attempt s)) "and the stuck reading derives from it: no run is stuck")
          (is (not= :stuck (:kind (d/activity s))))
          (is (= :job-not-running (refusal s {:command :record-outcome :job "t" :attempt 1 :outcome :completed}))))
        (testing "its exit recorded before the stuck report refuses the report, so no mark outlives the process"
          (let [[s] (run [ready unit-t hold {:command :record-outcome :job "t" :attempt 1 :outcome :cancelled}])]
            (is (= :job-not-running (refusal s (assoc stuck :reason :takeover))))
            (is (not= :stuck (:kind (d/activity s))))))))))

(deftest a-granted-landing-is-the-conductors-to-direct
  (let [[s] (run [{:command :open-unit :unit "u" :project "p" :goal "g" :session-cwd "/w"}
                  {:command :give-grant :grant :merge :by "person"}])]
    (is (= [:landing-granted] (keep #(#{:landing-granted} (:kind %)) (vals (:inbox s))))
        "the person's Land wakes the conductor, which nothing else would"))
  (let [[s] (run [{:command :open-unit :unit "u" :project "p" :goal "g" :session-cwd "/w"}
                  {:command :give-grant :grant :intent :by "person"}])]
    (is (not-any? #(= :landing-granted (:kind %)) (vals (:inbox s))) "a grant of another kind wakes nothing")))

(deftest each-grant-given-is-numbered
  (let [[s] (run [{:command :create-workstream :identity {:project :p :created-at "t"}}
                  {:command :give-grant :grant :intent :by "person"}
                  {:command :give-grant :grant :merge :by "person"}])]
    (is (= {:by "person" :occurrence 1} (get-in s [:grants :intent])))
    (is (= {:by "person" :occurrence 2} (get-in s [:grants :merge])))
    (let [[s2] (run [{:command :create-workstream :identity {:project :p :created-at "t"}}
                     {:command :give-grant :grant :merge :by "person"}
                     {:command :spend-grant :grant :merge}
                     {:command :give-grant :grant :merge :by "person"}])]
      (is (= 2 (get-in s2 [:grants :merge :occurrence]))
          "a grant given again after it was spent is another occurrence"))))

(defn- sent-back-state
  "A recorded workstream whose conductor job asked, with operator ask `a1` open on it about
   landing, a machine-failure ask `stop` open beside it, and the person's :merge grant held."
  []
  (first (run [{:command :create-workstream :identity {:project :p :created-at "t"}}
               {:command :start-job :job "k1" :unit nil :spec spec}
               {:command :record-outcome :job "k1" :outcome :asked :call {:id "c" :question "Land?"}}
               {:command :raise-operator-ask :ask "a1" :binds ["k1"] :content ready}
               {:command :start-job :job "k2" :unit nil :spec spec}
               {:command :record-outcome :job "k2" :outcome :asked :call {:id "c2" :question "Other?"}}
               {:command :raise-operator-ask :ask "a2" :binds ["k2"] :content ready}
               {:command :give-grant :grant :merge :by "person"}])))

(defn- send-back [state & {:as more}]
  (merge {:command :send-back :after (d/latest-seq state)
          :row {:kind :sent-back :at "t" :ext "edn"}
          :content (pr-str {:format :sent-back :words "rework it" :from :release-candidate})
          :asks ["a1"] :reason "sent back for rework"
          :merge-occurrence (get-in state [:grants :merge :occurrence])}
         more))

(deftest a-send-back-is-one-commit
  (let [s (sent-back-state)
        [s2 events r] (d/step s (send-back s))]
    (is (nil? r))
    (is (= [:entry-appended :operator-ask-withdrawn :grant-spent] (map :event events))
        "the record, the asks it named and the grant it read held, in one commit")
    (is (= [:sent-back] (map :kind (:ledger s2))))
    (is (= :withdrawn (get-in s2 [:operator-asks "a1" :status])))
    (is (= :open (get-in s2 [:operator-asks "a2" :status])) "an ask it was not handed stands")
    (is (not (contains? (:grants s2) :merge)))
    (is (= :resolved (get-in s2 [:jobs "k1" :status])) "the withdrawn ask's call is refused, as any withdrawal's")))

(deftest a-send-back-spends-only-the-grant-it-read
  (let [s  (sent-back-state)
        cmd (send-back s)
        ;; The grant read is spent and the person grants Land again before the send-back commits.
        s' (steps s [{:command :spend-grant :grant :merge} {:command :give-grant :grant :merge :by "person"}])
        [s2 events r] (d/step s' cmd)]
    (is (nil? r))
    (is (not-any? #(= :grant-spent (:event %)) events))
    (is (contains? (:grants s2) :merge) "a grant given after the sender read the core stands"))
  (let [s (sent-back-state)
        [s2 _ r] (d/step s (send-back s :merge-occurrence nil))]
    (is (nil? r))
    (is (contains? (:grants s2) :merge) "naming no occurrence spends none")))

(deftest a-send-back-is-refused-whole
  (let [s (sent-back-state)
        nothing-changed? (fn [cmd reason]
                           (let [[s2 events r] (d/step s cmd)]
                             (is (= reason (:reason r)) (pr-str cmd))
                             (is (nil? events))
                             (is (= s s2))))]
    (testing "the ledger moved since the sender read it"
      (nothing-changed? (send-back s :after 7) :stale))
    (testing "a named ask is not open"
      (nothing-changed? (send-back s :asks ["a1" "nope"]) :ask-not-open)
      (let [s3 (steps s [{:command :withdraw-operator-ask :ask "a1" :reason "moved"}])
            [_ _ r] (d/step s3 (send-back s3))]
        (is (= :ask-not-open (:reason r)))))
    (testing "a named ask is a machine failure"
      (let [s3 (steps s [{:command :raise-conductor-stop :ask "stop" :content ready}])
            [_ ev r] (d/step s3 (send-back s3 :asks ["a1" "stop"]))]
        (is (= :ask-is-a-machine-failure (:reason r)))
        (is (nil? ev))))
    (testing "it carries no :sent-back"
      (nothing-changed? (send-back s :row {:kind :note :at "t" :ext "edn"}) :send-back-needs-a-sent-back))))

(deftest a-completed-turn-leaves-its-workstream-open
  ;; Work that is over when its job completes is a run (`:start-unit-of-work`), never a unit: a unit's
  ;; job completing finishes nothing, whatever the command opening it carried.
  (let [[s]  (run [{:command :open-unit :unit "u" :project "brian" :goal "g" :session-cwd "/w"
                    :background? true}
                   {:command :start-job :job "t" :unit "u" :spec spec}])
        [s2] (d/step s {:command :record-outcome :job "t" :outcome :completed})]
    (is (not (:closed? s2)))
    (is (= :open (get-in s2 [:units "u" :status])))
    (is (not (contains? (get-in s2 [:units "u"]) :background?)) "the flag is not kept")))

(deftest a-stopped-conductor-asks-as-a-failure
  (let [stop  {:command :raise-conductor-stop :ask "stop" :content ready}
        [s]   (run [stop])]
    (is (= {:kind :asking :failed? true :failure-only? true} (d/activity s))
        "the only ask is the machine's own: the person owes a recovery, not an answer")
    (is (every? d/machine-ask? (d/awaiting-person s)))
    (testing "a question beside it is asked as well: the failure still stands, and is not the only ask"
      (let [[s2] (run [{:command :start-job :job "k1" :unit nil :spec spec}
                       {:command :record-outcome :job "k1" :outcome :asked :call {:id "c" :question "Go?"}}
                       {:command :raise-operator-ask :ask "a1" :binds ["k1"] :content ready}
                       stop])]
        (is (= {:kind :asking :failed? true} (d/activity s2)))
        (is (= [false true] (map d/machine-ask? (sort-by :id (d/awaiting-person s2)))))))))

(deftest an-ask-carries-its-failure-and-a-stuck-attempt-independently
  ;; :failed? and :stuck are separate facts about an :asking reading; either may be set alone or
  ;; with the other, and a reader of :asking accepts both.
  (let [[s] (run [{:command :open-unit :unit "x" :project "p" :goal "g" :session-cwd "/w"}
                  {:command :start-job :job "tx" :unit "x" :spec spec}
                  {:command :record-stuck :job "tx" :attempt 1 :reason :settled}
                  {:command :raise-conductor-stop :ask "stop" :content ready}])]
    (is (= {:kind :asking :failed? true :failure-only? true :stuck {:job "tx" :unit "x"}}
           (d/activity s)))
    (let [[s2] (d/step s {:command :record-outcome :job "tx" :attempt 1 :outcome :completed})]
      (is (= {:kind :asking :failed? true :failure-only? true} (d/activity s2))
          "the run's exit clears :stuck and leaves the failure"))))

;; ── runs ─────────────────────────────────────────────────────────────────────

(def a-run
  {:command :start-unit-of-work
   :unit-of-work {:id "review-queue-ab12" :project "brian" :trigger "review-queue" :goal "groom"
         :profile :lite :payload {:id "nightly-2026-11-25"}}
   :spec (assoc spec :ask? false)})

(defn- run-up
  "A run whose session came up at /w, and whose first job has started."
  []
  (first (run [a-run
               {:command :record-provision-outcome :unit "review-queue-ab12" :attempt "a" :want :up :outcome :done
                :cwd "/w"}
               {:command :start-job :job "review-queue-ab12 first" :unit "review-queue-ab12"
                :spec (assoc spec :ask? false)}])))

(deftest a-run-is-one-unit-provisioned-with-its-profile
  (let [[s] (run [a-run])]
    (is (= :starting (d/unit-of-work-status s)))
    (is (= [{:unit "review-queue-ab12" :want :up :project "brian" :cwd nil :profile :lite}] (d/sessions-owed s))
        "owed with the profile the provisioner makes it with")
    (testing "its first job starts once its session is up"
      (is (= :running (d/unit-of-work-status (run-up)))))
    (testing "only an empty stream starts a run"
      (is (= :stream-not-empty (refusal (first (run two-units)) a-run))))))

(deftest a-run-admits-no-workstream-command
  (let [s (run-up)]
    (doseq [c [{:command :post-chat :message "m" :text "hi"}
               {:command :open-unit :unit "x" :project "brian" :goal "g"}
               {:command :append-entry :row {:seq 1 :kind :note :at "t" :ext "md"} :content "x"}
               {:command :close-workstream}
               ;; [unit-of-work-admits-no-hold]
               {:command :hold-unit :unit (first (keys (:units s)))}
               a-run]]
      (is (= :not-a-unit-of-work-command (refusal s c)) (pr-str (:command c))))
    (is (= :a-unit-of-work-has-no-conductor (refusal s {:command :start-job :job "c" :unit nil :spec spec})))))

(deftest a-run-is-over-when-its-turn-ends
  (doseq [[outcome status] [[:completed :done] [:failed :failed] [:cancelled :cancelled]]]
    (let [[s] (d/step (run-up) {:command :record-outcome :job "review-queue-ab12 first" :outcome outcome})]
      (is (= status (d/unit-of-work-status s)))
      (is (empty? (:inbox s)) "nobody hears a run's outcome")
      (is (= [{:unit "review-queue-ab12" :want :destroyed :project "brian" :cwd "/w" :profile :lite}]
             (d/sessions-owed s)))
      (is (empty? (d/violations s)))
      (is (= {:project "brian" :status status :closed? true :asking? false}
             (select-keys (d/summary s) [:project :status :closed? :asking?]))))))

(deftest a-run-that-asks-failed
  (let [[s] (d/step (run-up) {:command :record-outcome :job "review-queue-ab12 first" :outcome :asked
                              :call {:id "c" :question "Go?"}})]
    (is (= :failed (d/unit-of-work-status s)))
    (is (= {:reason :asked-without-a-workstream} (get-in s [:jobs "review-queue-ab12 first" :detail])))
    (is (empty? (d/awaiting-person s)))))

(deftest a-run-whose-session-never-came-up-failed
  (let [[s] (run [a-run
                  {:command :record-provision-outcome :unit "review-queue-ab12" :attempt "a" :want :up :outcome :failed
                   :detail "no disk"}])]
    (is (= :failed (d/unit-of-work-status s)))
    (is (= "no disk" (:detail (d/summary s))))
    (is (empty? (:inbox s)))
    (is (empty? (d/first-jobs-owed s)))))

(deftest a-run-folds-from-its-events
  (let [s (run-up)
        [_ events] (run [a-run
                         {:command :record-provision-outcome :unit "review-queue-ab12" :attempt "a" :want :up
                          :outcome :done :cwd "/w"}
                         {:command :start-job :job "review-queue-ab12 first" :unit "review-queue-ab12"
                          :spec (assoc spec :ask? false)}])]
    (is (= s (d/fold events)))))

;; ── a command run: its Job runs an argv, with no session ──────────────────────

(def command-spec {:executor :command :argv ["bb" "nido:test"] :cwd "/c/nido"})

(def a-command-run
  {:command :start-unit-of-work
   :unit-of-work {:id "nightly-suite-ab12" :project "nido" :trigger "nightly-suite" :goal "nightly"
                  :payload {:id "2026-12-17T00:00:00Z"}}
   :spec command-spec})

(defn- command-run-up []
  (first (run [a-command-run
               {:command :start-job :job "nightly-suite-ab12 first" :unit "nightly-suite-ab12"
                :spec command-spec}])))

(deftest a-command-run-owes-no-session
  (let [[s] (run [a-command-run])]
    (is (nil? (d/session-want s (get-in s [:units "nightly-suite-ab12"]))))
    (is (empty? (d/sessions-owed s)) "no session is brought up for it")
    (is (= [{:unit "nightly-suite-ab12" :job "nightly-suite-ab12 first" :spec command-spec}] (d/first-jobs-owed s))
        "its first Job is owed with its session never up")
    (testing "it starts where its spec says, with no session"
      (let [s2 (command-run-up)]
        (is (= :running (d/unit-of-work-status s2)))
        (is (= "/c/nido" (get-in s2 [:jobs "nightly-suite-ab12 first" :spec :cwd])))
        (is (empty? (d/violations s2)) "and the state it runs in is legal")
        (is (empty? (d/first-jobs-owed s2)))))
    (testing "once over, still no session is owed"
      (let [[s3] (d/step (command-run-up) {:command :record-outcome :job "nightly-suite-ab12 first" :outcome :completed})]
        (is (= :done (d/unit-of-work-status s3)))
        (is (empty? (d/sessions-owed s3)))
        (is (empty? (d/violations s3)))))))

(deftest a-command-spec-needs-an-argv-and-a-directory
  (doseq [bad [(dissoc command-spec :argv) (assoc command-spec :argv []) (assoc command-spec :argv ["bb" 1])
               (dissoc command-spec :cwd)]]
    (is (= :job-needs-instructions (refusal d/empty-state (assoc a-command-run :spec bad))) (pr-str bad))))

(deftest a-command-job-runs-only-in-a-unit-of-work
  ;; a workstream's unit admits a hold, and a held unit's turn reports nothing that is kept
  (let [[s] (run two-units)]
    (is (= :command-job-needs-a-unit-of-work
           (refusal s {:command :start-job :job "j" :unit "brian" :spec (assoc command-spec :cwd "/w")})))
    (is (= :command-job-needs-a-unit-of-work
           (refusal s {:command :start-job :job "j" :unit nil :spec command-spec})))
    (is (= :command-job-needs-a-unit-of-work
           (refusal s {:command :start-job :job "j" :unit nil :now 1
                       :spec (assoc command-spec :job-type d/core-rebase :rebase-onto "c1")}))
        "marked as the core's rebase but of no unit, it is no rebase")
    (is (= :command-job-needs-a-unit-of-work
           (refusal d/empty-state {:command :open-unit :unit "u" :project "nido" :goal "g"
                                   :first-job {:job "u first" :spec command-spec}}))))
  (testing "and a UnitOfWork admits no hold"
    (let [s (steps d/empty-state [{:command :start-unit-of-work
                                   :unit-of-work {:id "w" :project "nido" :goal "g"} :spec command-spec}])]
      (is (= :not-a-unit-of-work-command (refusal s {:command :hold-unit :unit "w"}))))))

(deftest a-command-jobs-report-is-kept-whatever-it-ended-as
  (doseq [[outcome status] [[:completed :done] [:failed :failed]]]
    (let [report {:subject "abc123" :summary "s"}
          [s] (d/step (command-run-up) {:command :record-outcome :job "nightly-suite-ab12 first"
                                        :outcome outcome :output report})]
      (is (= status (d/unit-of-work-status s)))
      (is (= report (get-in s [:jobs "nightly-suite-ab12 first" :output])))
      (is (= report (:output (d/summary s))) "its run's summary carries it")))
  (testing "a skill run's Job keeps no output it was handed"
    (let [[s] (d/step (run-up) {:command :record-outcome :job "review-queue-ab12 first" :outcome :failed
                                :output {:subject "x"}})]
      (is (nil? (:output (d/summary s)))))))

(deftest a-command-run-folds-from-its-events
  (let [[s events] (run [a-command-run
                         {:command :start-job :job "nightly-suite-ab12 first" :unit "nightly-suite-ab12"
                          :spec command-spec}
                         {:command :record-outcome :job "nightly-suite-ab12 first" :outcome :failed
                          :output {:subject "abc"}}])]
    (is (= s (d/fold events)))))

;; ── a session lost with its host ─────────────────────────────────────────────

(deftest a-lost-session-is-owed-again-on-its-worktree
  (let [[s] (run [{:command :open-unit :unit "u" :project "brian" :goal "g" :session-cwd "/w/u"}])
        [s2] (d/step s {:command :record-session-lost :unit "u"})]
    (is (= {:status :none :cwd "/w/u"} (get-in s2 [:units "u" :session])))
    (is (= [{:unit "u" :want :up :project "brian" :cwd "/w/u"}] (d/sessions-owed s2))
        "an open unit's session is owed up again, on its worktree")
    (is (empty? (d/violations s2)))
    (testing "only a session recorded ready is lost"
      (is (= :session-not-ready (refusal s2 {:command :record-session-lost :unit "u"}))))
    (testing "never under a job still running in it"
      (let [[s3] (d/step s {:command :start-job :job "t" :unit "u" :spec spec})]
        (is (= :job-running (refusal s3 {:command :record-session-lost :unit "u"})))))))

;; ── records: what a run did, and journals ────────────────────────────────────

(def ^:private a-journal {:command :open-journal :journal {:project "nido" :name "improvement"}})

(deftest a-journal-holds-records-of-any-kind-in-order
  (let [[s] (run [a-journal
                  {:command :append-record :record {:kind :decision :address "a" :verdict :accept} :after 0}
                  {:command :append-record :record {:kind :landing :commit "c1"} :after 1}])]
    (is (= 2 (d/record-count s)))
    (is (= {:decision 1 :landing 2} (:record-newest s))
        "each kind's newest record; the records themselves are kept beside the state, not in it")
    (is (not (contains? s :records)))
    (is (empty? (d/violations s)))
    (is (= {:project "nido" :journal {:project "nido" :name "improvement"} :last-seq 2
            :closed? false :asking? false}
           (d/summary s)))
    (testing "an append names the seq its author read; the later of two racing is refused"
      (is (= :stale (refusal s {:command :append-record :record {:kind :decision} :after 1}))))
    (testing "a record is a map with a keyword :kind, and the core numbers it"
      (is (= :record-needs-a-kind (refusal s {:command :append-record :record {:kind "x"} :after 2})))
      (is (= :record-names-its-own-seq (refusal s {:command :append-record :record {:kind :x :seq 9} :after 2}))))
    (testing "a journal admits nothing but records"
      (doseq [c [{:command :open-unit :unit "x" :project "nido" :goal "g"} {:command :post-chat :message "m" :text "hi"}
                 a-journal a-run]]
        (is (= :not-a-journal-command (refusal s c)) (pr-str (:command c)))))
    (testing "only an empty stream becomes a journal"
      (is (= :stream-not-empty (refusal (first (run two-units)) a-journal))))))

(deftest a-workstream-holds-no-records
  (is (= :not-a-record-stream
         (refusal (first (run two-units)) {:command :append-record :record {:kind :x} :after 0}))))

(deftest a-run-records-what-it-did-while-it-runs
  (let [[s] (d/step (run-up) {:command :append-record :record {:kind :proposal :obs 1} :after 0})]
    (is (= 1 (d/record-count s)))
    (is (not (contains? (d/summary s) :records)) "a summary carries no records")
    (let [[over] (d/step s {:command :record-outcome :job "review-queue-ab12 first" :outcome :completed})]
      (is (= :unit-of-work-is-over (refusal over {:command :append-record :record {:kind :proposal} :after 1}))
          "once its unit finished, nothing is added to what the run did"))))

(deftest records-fold-from-their-events
  (let [cs [a-journal {:command :append-record :record {:kind :k} :after 0}]
        [s events] (reduce (fn [[st evs] c] (let [[st' e] (d/step st c)] [st' (into evs e)])) [d/empty-state []] cs)]
    (is (= s (d/fold events)))))

;; ── a refused destroy ───────────────────────────────────────────────────────

(defn- unit-ready-at
  "Commands opening unit `u` and recording its session up at `cwd`."
  [u cwd]
  [{:command :open-unit :unit u :project "p" :goal "g"}
   {:command :record-provision-outcome :unit u :attempt (str "up-" u) :want :up :outcome :done :cwd cwd}])

(def ^:private refusal-detail
  "Refusing to destroy session p: /src/p is not its own to remove — it is the project directory /src/p")

(deftest a-refused-destroy-is-terminal-and-never-reads-destroyed
  (doseq [[how ends] [[:closed [{:command :record-merge :unit "u"} {:command :close-workstream}]]
                      [:discarded [{:command :retract-unit-goal :unit "u"} {:command :discard-workstream}]]]]
    (testing (str "on a " (name how) " workstream")
      (let [begin (cons {:command :create-workstream :identity id*} (unit-ready-at "u" "/src/p"))
            [s0] (run (into (vec begin) ends))
            _    (is (= [{:unit "u" :want :destroyed :project "p" :cwd "/src/p"}] (d/sessions-owed s0)))
            [s]  (run (into (into (vec begin) ends)
                            [{:command :record-provision-outcome :unit "u" :attempt "d1" :want :destroyed
                              :outcome :refused :detail refusal-detail :why-kept "not its own"}]))
            sess (get-in s [:units "u" :session])]
        (is (= :refused (:status sess)) "never :destroyed, never :failed")
        (is (= "/src/p" (:cwd sess)) "the path kept stays on the session")
        (is (= refusal-detail (:detail sess)) "with the refusal's detail")
        (is (= "not its own" (:why-kept sess)) "and the reason a page shows")
        (is (= [{:unit "u" :cwd "/src/p" :detail refusal-detail :why-kept "not its own"}] (d/refused-sessions s)))
        (is (empty? (d/sessions-owed s)) "and nothing is owed for it again, so no second attempt is made")
        (is (= :session-not-failed (refusal s {:command :retry-provision :unit "u"}))
            "nor a retry")
        (is (not-any? #(= :session-failed (:kind %)) (vals (:inbox s))) "a refusal is no failure")))))

(deftest only-a-destroy-is-recorded-refused
  (doseq [want [:up :stopped]]
    (let [[s] (run (cond-> [{:command :open-unit :unit "u" :project "p" :goal "g"}]
                     (= :stopped want) (into [{:command :record-provision-outcome :unit "u" :attempt "a" :want :up
                                               :outcome :done :cwd "/w"}
                                              {:command :retract-unit-goal :unit "u"}])))]
      (is (= :refused-is-a-destroys
             (refusal s {:command :record-provision-outcome :unit "u" :attempt "b" :want want :outcome :refused
                         :detail "x"}))
          (str "refused for a " want " attempt"))
      (is (nil? (refusal s {:command :record-provision-outcome :unit "u" :attempt "b" :want want :outcome :failed
                            :detail "x"}))
          (str "a " want " attempt that met the refusal records it :failed")))))

(deftest only-an-up-that-came-up-sets-the-sessions-cwd
  (testing "a failed :up carrying a cwd is refused, and the unit keeps no cwd"
    (let [[s] (run [{:command :open-unit :unit "u" :project "p" :goal "g"}])]
      (is (= :cwd-only-from-an-up
             (refusal s {:command :record-provision-outcome :unit "u" :attempt "a" :want :up :outcome :failed
                         :cwd "/src/p" :detail "x"})))))
  (testing "a refused destroy carrying a cwd is refused, so it cannot overwrite the kept path"
    (let [[s] (run (into (vec (cons {:command :create-workstream :identity id*} (unit-ready-at "u" "/w/u")))
                         [{:command :record-merge :unit "u"} {:command :close-workstream}]))]
      (is (= :cwd-only-from-an-up
             (refusal s {:command :record-provision-outcome :unit "u" :attempt "d1" :want :destroyed :outcome :refused
                         :cwd "/elsewhere" :detail "x"})))))
  (testing "a ledger whose failed :up carried a cwd folds without it"
    (let [s (d/fold [{:event :unit-opened :unit "u" :project "p" :goal "g"}
                     {:event :provision-recorded :unit "u" :want :up :attempt "a" :outcome :failed :cwd "/src/p"
                      :detail "x"}])]
      (is (nil? (get-in s [:units "u" :session :cwd]))))))

;; ── control giving up on a want ─────────────────────────────────────────────

(deftest control-gives-up-on-a-want-and-nothing-more-is-owed-for-it-until-it-changes
  (let [merged (first (run (into (vec (cons {:command :create-workstream :identity id*} (unit-ready-at "u" "/w/u")))
                                 [{:command :record-merge :unit "u"}])))
        stop   (fn [& {:as more}] (merge {:command :record-provision-outcome :unit "u" :attempt "s" :want :stopped
                                          :outcome :failed :detail "jj lock"}
                                         more))]
    (is (= [{:unit "u" :want :stopped :project "p" :cwd "/w/u"}] (d/sessions-owed merged)))
    (testing "only a failure gives up"
      (is (= :only-a-failure-gives-up (refusal merged (stop :outcome :done :gave-up? true)))))
    (testing "and only on the want the session has now"
      (is (= :gave-up-on-a-past-want (refusal merged (stop :want :up :gave-up? true))))
      (is (= :gave-up-on-a-past-want (refusal merged (stop :want :destroyed :gave-up? true)))))
    (testing "an outcome names a want the core knows, of a unit it has"
      (is (= :unknown-want (refusal merged (stop :want :sideways))))
      (is (= :no-such-unit (refusal merged (stop :unit "nobody")))))
    (let [gave-up (steps merged [(stop :gave-up? true)])]
      (is (= :stopped (get-in gave-up [:units "u" :session :gave-up])))
      (is (= :failed (get-in gave-up [:units "u" :session :status])))
      (is (empty? (d/sessions-owed gave-up)) "nothing more is owed at the want given up on")
      (let [retried (steps gave-up [{:command :retry-provision :unit "u" :now 5}])]
        (is (= :failed (get-in retried [:units "u" :session :status]))
            "a retried stop keeps the session as brought up: it is still to be taken down")
        (is (= [:stopped] (map :want (d/sessions-owed retried))) "and owes the stop again"))
      (is (= :none (get-in (d/evolve gave-up {:event :provision-retried :unit "u"}) [:units "u" :session :status]))
          "a retry recorded before the rule, carrying no choice, folds as it did")
      (testing "a want that changes is owed again"
        (let [closed (steps gave-up [{:command :close-workstream}])]
          (is (= [{:unit "u" :want :destroyed :project "p" :cwd "/w/u"}] (d/sessions-owed closed)))))
      (testing "a later outcome at the want clears it"
        (let [stopped (steps gave-up [(stop :attempt "s2" :outcome :done :detail nil)])]
          (is (nil? (get-in stopped [:units "u" :session :gave-up])))
          (is (= :stopped (get-in stopped [:units "u" :session :status]))))
        (let [failed-again (steps gave-up [(stop :attempt "s2")])]
          (is (nil? (get-in failed-again [:units "u" :session :gave-up])))
          (is (= [:stopped] (map :want (d/sessions-owed failed-again))) "and owes it again")))
      (let [[s events] (run (into (vec (cons {:command :create-workstream :identity id*} (unit-ready-at "u" "/w/u")))
                                  [{:command :record-merge :unit "u"} (stop :gave-up? true)]))]
        (is (= [:provision-recorded :provision-gave-up] (map :event (take-last 2 events))))
        (is (= s (d/fold events)) "and it folds from its events")))))

;; ── notices and the landing mark ─────────────────────────────────────────────

(deftest a-notice-is-posted-once-and-is-no-persons-input
  (let [[s] (run [{:command :post-notice :notice "wake:census:3" :text "Census #3: 2 remaining."}])
        item (first (vals (:inbox s)))]
    (is (= #{"wake:census:3"} (:notices s)))
    (is (= {:kind :notice :notice "wake:census:3" :text "Census #3: 2 remaining."} (dissoc item :id)))
    (is (empty? (:chat s)) "a notice never reaches the chat")
    (is (not (contains? d/person-input-kinds (:kind item))))
    (is (= :notice-exists (refusal s {:command :post-notice :notice "wake:census:3" :text "again"})))
    (testing "once heard, its id is still held"
      (let [[s2] (run [{:command :post-notice :notice "wake:census:3" :text "t"}
                       {:command :start-job :job "c1" :unit nil :spec spec :hears :whole-inbox}])]
        (is (empty? (:inbox s2)))
        (is (= :notice-exists (refusal s2 {:command :post-notice :notice "wake:census:3" :text "t"})))))
    (is (= :workstream-closed
           (refusal (assoc s :closed? true) {:command :post-notice :notice "n" :text "t"})))))

(def ^:private landing-unit
  [{:command :open-unit :unit "u" :project "brian" :goal "g" :session-cwd "/w"}
   {:command :start-job :job "t1" :unit "u" :spec spec}])

(deftest a-unit-turn-ending-under-the-merge-grant-is-marked
  (testing "ended failed while the grant is held: marked"
    (let [[s] (run (into landing-unit [{:command :give-grant :grant :merge :by "person"}
                                       {:command :record-outcome :job "t1" :outcome :failed}]))]
      (is (true? (get-in s [:jobs "t1" :ended-under-merge?])))))
  (testing "a job already running when the grant is given is marked too"
    (let [[s] (run (into landing-unit [{:command :give-grant :grant :merge :by "person"}
                                       {:command :record-outcome :job "t1" :outcome :cancelled}]))]
      (is (true? (get-in s [:jobs "t1" :ended-under-merge?])))))
  (testing "completed, or ended with no grant held: not marked"
    (let [[s] (run (into landing-unit [{:command :give-grant :grant :merge :by "person"}
                                       {:command :record-outcome :job "t1" :outcome :completed}]))]
      (is (nil? (get-in s [:jobs "t1" :ended-under-merge?]))))
    (let [[s] (run (conj landing-unit {:command :record-outcome :job "t1" :outcome :failed}))]
      (is (nil? (get-in s [:jobs "t1" :ended-under-merge?])))))
  (testing "a hold cancelling the unit's job under the grant marks it"
    (let [[s] (run (into landing-unit [{:command :give-grant :grant :merge :by "person"}
                                       {:command :hold-unit :unit "u"}]))]
      (is (true? (get-in s [:jobs "t1" :ended-under-merge?])))))
  (testing "an ask concerning the unit, cancelling its running job under the grant, marks it"
    (let [[s] (run (into landing-unit [{:command :open-unit :unit "v" :project "brian" :goal "g" :session-cwd "/w"}
                                       {:command :start-job :job "t2" :unit "v" :spec spec}
                                       {:command :record-outcome :job "t2" :outcome :asked :call {:id "c" :question "Go?" :explored "x" :options [{:option "A" :consequence "x"}] :recommendation "A"}}
                                       {:command :give-grant :grant :merge :by "person"}
                                       {:command :raise-operator-ask :ask "a" :binds ["t2"] :concerns "u" :content ready}]))]
      (is (true? (get-in s [:jobs "t1" :ended-under-merge?])))))
  (testing "once the unit merged, the grant is gone and nothing is marked"
    (let [[s] (run (into landing-unit [{:command :give-grant :grant :merge :by "person"}
                                       {:command :record-merge :unit "u"}]))]
      (is (nil? (get-in s [:jobs "t1" :ended-under-merge?]))))))

;; A merge is recorded from inside the unit job that ran the landing (`land:record` under
;; `nido:workstream:pr:land`), and that job has more to do after it — a push-main landing upgrades
;; the core next. So a merge never ends the unit's job: the job runs on to its own end, and only then
;; is the session owed taken down.
(deftest a-merge-lets-its-units-running-job-finish-before-the-session-goes
  (let [running (into [{:command :create-workstream :identity id*}] (unit-ready-at "u" "/w/u"))
        running (conj running {:command :start-job :job "t1" :unit "u" :spec spec})
        [merged] (run (conj running {:command :record-merge :unit "u"}))]
    (is (= :merged (get-in merged [:units "u" :status])))
    (is (= :running (get-in merged [:jobs "t1" :status])) "the merge does not end the job")
    (is (empty? (d/sessions-owed merged)) "nor is the session owed taken down under it")
    (is (empty? (d/violations merged)))
    (testing "once the job ends, the stop is owed"
      (let [ended (steps merged [{:command :record-outcome :job "t1" :outcome :completed}])]
        (is (= [{:unit "u" :want :stopped :project "p" :cwd "/w/u"}] (d/sessions-owed ended)))))
    (testing "closed meanwhile, the destroy waits for the job too"
      (let [closed (steps merged [{:command :close-workstream}])]
        (is (:closed? closed))
        (is (empty? (d/sessions-owed closed)))
        (is (= [:destroyed] (map :want (d/sessions-owed (steps closed [{:command :record-outcome :job "t1"
                                                                           :outcome :completed}])))))))
    (testing "no new job starts on the merged unit"
      (is (= :unit-not-open (refusal merged {:command :start-job :job "t2" :unit "u" :spec spec}))))))

;; A host boot records lost the session of a unit whose job waits on its ask (the job is not
;; running, so nothing holds the loss back); answering the ask must not resume the job into the
;; session that is gone. The resume waits for the session control owes back up.
(deftest a-job-whose-session-was-lost-while-it-asked-resumes-once-the-session-is-back
  (let [[asked] (run (into [{:command :create-workstream :identity id*}]
                           (concat (unit-ready-at "u" "/w/u")
                                   [{:command :start-job :job "t1" :unit "u" :spec spec}
                                    {:command :record-outcome :job "t1" :outcome :asked
                                     :call (assoc ready :id "c1")}
                                    {:command :record-session-lost :unit "u"}
                                    {:command :answer-call :job "t1" :answer "yes"}])))]
    (is (= :resolved (get-in asked [:jobs "t1" :status])))
    (is (= :session-not-ready (refusal asked {:command :resume-job :job "t1"}))
        "no resume into a lost session")
    (is (= [:up] (map :want (d/sessions-owed asked))) "the session is owed up again")
    (let [back (steps asked [{:command :record-provision-outcome :unit "u" :attempt "up-again"
                              :want :up :outcome :done :cwd "/w/u"}
                             {:command :resume-job :job "t1"}])]
      (is (= :running (get-in back [:jobs "t1" :status])) "resumed once the session is back")
      (is (empty? (d/violations back))))))

;; [landing-refusal-marked]: both halves of a failed landing carry the occurrence of the grant
;; held when the fold marked them, so a reader tells a failure of the grant held now from one of a
;; grant since spent and given again.
(deftest a-rebase-entry-is-appended-only-by-its-command
  ;; [rebase-entry-only-by-its-command] the log keeps a rebase as its entry, so one appended by
  ;; hand would be folded back as a rebase nobody made
  (let [[s] (run (into [{:command :create-workstream :identity id*}] landing-unit))]
    (doseq [k [:rebased :rebase-failed]]
      (is (= :a-rebase-is-recorded-by-its-own-command
             (refusal s {:command :append-entry :after 0 :row (row* k)
                         :content (pr-str {:format k :unit "nobody" :onto "c9"})}))))))

(deftest a-failed-landing-is-marked-with-the-grant-it-failed-under
  (testing "a job's mark names the occurrence of the grant held"
    (let [[s] (run (into landing-unit [{:command :give-grant :grant :merge :by "person"}
                                       {:command :record-outcome :job "t1" :outcome :failed}]))]
      (is (= (get-in s [:grants :merge :occurrence]) (get-in s [:jobs "t1" :merge-occurrence])))))
  (let [base (into [{:command :create-workstream :identity id*}] landing-unit)
        refused "{:format :landing :step :refused :words \"no\"}"]
    (testing "a :landing step refused under the held grant marks the open unit with its occurrence"
      (let [[s] (run (into base [{:command :give-grant :grant :merge :by "nido"}
                                 {:command :append-entry :after 0 :row (row* :landing) :content refused}]))]
        (is (= (get-in s [:grants :merge :occurrence]) (get-in s [:units "u" :landing-refused-under])))))
    (testing "a :landing step ejected from the merge queue under the held grant marks it as a refusal does, and each step is kept by its seq"
      (let [[s] (run (into base [{:command :give-grant :grant :merge :by "nido"}
                                 {:command :append-entry :after 0 :row (row* :landing) :content refused}
                                 {:command :append-entry :after 1 :row (row* :landing)
                                  :content "{:format :landing :step :ejected :pr \"u\" :event-id \"e\"}"}]))]
        (is (= (get-in s [:grants :merge :occurrence]) (get-in s [:units "u" :landing-refused-under])))
        (is (= [{:seq 1 :step :refused} {:seq 2 :step :ejected}]
               (get-in s [:units "u" :landing-refusals])))))
    (testing "a step submitted, or refused with no grant held, marks nothing"
      (let [[s] (run (into base [{:command :give-grant :grant :merge :by "nido"}
                                 {:command :append-entry :after 0 :row (row* :landing)
                                  :content "{:format :landing :step :submitted :via :auto}"}]))]
        (is (nil? (get-in s [:units "u" :landing-refused-under]))))
      (let [[s] (run (conj base {:command :append-entry :after 0 :row (row* :landing) :content refused}))]
        (is (nil? (get-in s [:units "u" :landing-refused-under])))))
    (testing "a step submitted takes off what failed under the grant before it, and a failure after it counts"
      ;; [submitted-clears-the-failures-before-it]
      (let [submitted "{:format :landing :step :submitted :pr \"o/r#1\" :via :queue}"
            before    (into base [{:command :give-grant :grant :merge :by "nido"}
                                  {:command :record-outcome :job "t1" :outcome :failed}
                                  {:command :append-entry :after 0 :row (row* :landing) :content refused}
                                  {:command :append-entry :after 1 :row (row* :landing) :content submitted}])
            n         #(get-in % [:grants :merge :occurrence])
            [s events] (run before)]
        (is (nil? (get-in s [:units "u" :landing-refused-under])))
        (is (nil? (get-in s [:jobs "t1" :merge-occurrence])))
        (is (true? (get-in s [:jobs "t1" :ended-under-merge?])) "that turn still failed")
        (is (= [{:seq 1 :step :refused}] (get-in s [:units "u" :landing-refusals])) "and that step was still refused")
        (is (= s (d/fold events)))
        (let [[s] (run (conj before {:command :append-entry :after 2 :row (row* :landing) :content refused}))]
          (is (= (n s) (get-in s [:units "u" :landing-refused-under]))))
        (let [[s] (run (into before [{:command :start-job :job "t10" :unit "u" :spec spec}
                                     {:command :record-outcome :job "t10" :outcome :failed}]))]
          (is (= (n s) (get-in s [:jobs "t10" :merge-occurrence]))))))
    (testing "a PR added to the merge queue takes off a removal recorded before it, late as it may be"
      ;; [submitted-clears-the-failures-before-it] The removal the new landing answered is recorded
      ;; after that landing was submitted; or the PR was moved within the queue, submitted by nobody.
      (let [step      #(pr-str (merge {:format :landing :pr "o/r#1"} %))
            submitted (step {:step :submitted :via :queue})
            ejected   (step {:step :ejected :event-id "e1" :event-at "t1" :reason "failed_checks"})
            queued    (step {:step :queued :event-id "e2" :event-at "t2"})
            landed    (fn [steps]
                        (let [commands (into (conj base {:command :give-grant :grant :merge :by "person"})
                                             (map-indexed (fn [i c] {:command :append-entry :after i :row (row* :landing) :content c}))
                                             steps)
                              [s]      (run commands)
                              held     (run-through-the-log commands)]
                          ;; the log keeps of a landing's content only its step
                          (is (= (:units s) (:units held)) "the state folded from the log's rows is marked alike")
                          (is (= (:ledger s) (:ledger held)))
                          held))
            failed?   #(= (get-in % [:grants :merge :occurrence]) (get-in % [:units "u" :landing-refused-under]))]
        (is (failed? (landed [submitted ejected])) "control: removed, and not added again")
        (is (not (failed? (landed [submitted ejected queued]))))
        (is (not (failed? (landed [submitted (step {:step :queued :event-id "e0" :event-at "t0"}) ejected queued]))) "moved within the queue")
        (testing "nor does a removal older than an add recorded before it fail the landing, late as it is"
          (is (not (failed? (landed [submitted queued ejected]))))
          (is (= [{:seq 3 :step :ejected :at "t1"}]
                 (get-in (landed [submitted queued ejected]) [:units "u" :landing-refusals])) "it still happened")
          (is (not (failed? (landed [submitted queued (step {:step :queued :event-id "e0" :event-at "t0"}) ejected])))
              "the newest add decides, in whatever order the adds were recorded")
          (is (failed? (landed [submitted queued (step {:step :ejected :event-id "e4" :event-at "t2"})]))
              "within one second the ledger's order stands")
          (is (failed? (landed [submitted (step {:step :queued :pr "o/r#2" :event-id "e2" :event-at "t2"}) ejected]))
              "the add of another PR says nothing of this one")
          (is (failed? (landed [submitted queued (step {:step :ejected :event-id "e1"})])) "nor is a removal of an unknown time"))
        (testing "but an add that happened before the removal, recorded after it, takes off nothing"
          (is (failed? (landed [submitted ejected (step {:step :queued :event-id "e0" :event-at "t0"})])))
          (is (failed? (landed [submitted ejected (step {:step :queued :event-id "e0"})])) "nor one of an unknown time")
          (is (not (failed? (landed [submitted ejected (step {:step :queued :event-id "e2" :event-at "t1"})])))
              "within one second the ledger's order stands"))
        (is (= [{:seq 2 :step :ejected :at "t1"}] (get-in (landed [submitted ejected queued]) [:units "u" :landing-refusals]))
            "that removal still happened")
        (is (failed? (landed [submitted ejected queued (step {:step :ejected :event-id "e3" :event-at "t3"})]))
            "a removal after it counts")))
    (testing "a grant spent and given again is a new occurrence the old marks do not name"
      (let [[s] (run (into base [{:command :give-grant :grant :merge :by "person"}
                                 {:command :append-entry :after 0 :row (row* :landing) :content refused}
                                 {:command :spend-grant :grant :merge}
                                 {:command :give-grant :grant :merge :by "nido"}]))]
        (is (not= (get-in s [:grants :merge :occurrence]) (get-in s [:units "u" :landing-refused-under])))))))

;; ── a person's blocker answer and Wake reach the conductor ───────────────────

(deftest a-blocker-answer-puts-one-person-item-in-the-inbox
  (let [[s events] (run [{:command :create-workstream :identity id*}
                         {:command :append-entry :after 0 :row (row* :blocker) :content "{:format :blocker}"}
                         {:command :append-entry :after 1 :row (row* :blocker-answered)
                          :content "{:format :blocker-answered :blocker-seq 1 :summary \"go\"}"}])
        items (vals (:inbox s))]
    (is (= [{:kind :blocker-answered :seq 2}] (map #(dissoc % :id) items))
        "exactly one item, naming the answer's seq")
    (is (every? #(d/person-input-kinds (:kind %)) items) "and it is the person's input")
    (is (= [:entry-appended :blocker-answer-heard] (map :event (take-last 2 events))))
    (is (= 2 (:seq (:row (first (filter #(= :entry-appended (:event %)) (take-last 2 events))))))
        "the entry's own event comes first, carrying its seq")
    (is (= s (d/fold events)))
    (testing "any other entry fills no inbox"
      (let [[s2] (d/step s {:command :append-entry :after 2 :row (row* :note) :content "n"})]
        (is (= (:inbox s) (:inbox s2)))))))

(deftest events-recorded-before-a-blocker-answer-woke-fold-as-before
  (testing "an :entry-appended of a :blocker-answered row, as recorded before this change, changes
            only the ledger: a rebuilt store wakes no past answer and renumbers no inbox id"
    (let [old [{:event :workstream-created :identity id*}
               {:event :entry-appended :row (assoc (row* :blocker) :seq 1) :content "b"}
               {:event :entry-appended :row (assoc (row* :blocker-answered) :seq 2) :content "a"}
               {:event :chat-posted :message "m" :text "hi"}]
          s (d/fold old)]
      (is (= ["#1 chat"] (keys (:inbox s))))
      (is (= 1 (:inbox-seq s)))
      (is (= [1 2] (map :seq (:ledger s))))))
  (testing "every kind of entry folds to the ledger alone"
    (doseq [k [:blocker-answered :note :design :intent]]
      (let [s (d/fold [{:event :workstream-created :identity id*}
                       {:event :entry-appended :row (assoc (row* k) :seq 1) :content "x"}])]
        (is (empty? (:inbox s)) (str k))
        (is (zero? (:inbox-seq s 0)) (str k))))))

(deftest the-person-wakes-a-stalled-conductor
  (let [[s] (run [{:command :create-workstream :identity id*}])
        [s2 events] (d/step s {:command :wake-conductor :by :person})]
    (is (= [:conductor-woken] (map :event events)))
    (is (= [{:kind :woken :by :person}] (map #(dissoc % :id) (vals (:inbox s2)))))
    (is (d/person-input-kinds :woken) "the waking is the person's input"))
  (testing "refused where waking is not the person's to give this way"
    (is (= :no-such-workstream (refusal d/empty-state {:command :wake-conductor :by :person})))
    (let [[s] (run [{:command :create-workstream :identity id*} {:command :close-workstream}])]
      (is (= :workstream-closed (refusal s {:command :wake-conductor :by :person}))))
    (let [[s] (run [{:command :create-workstream :identity id*}
                    {:command :raise-conductor-stop :ask "stop" :content ready}])]
      (is (= :conductor-stopped (refusal s {:command :wake-conductor :by :person}))
          "a stopped conductor is woken through its stop ask"))
    (let [[s] (run [{:command :create-workstream :identity id*}
                    {:command :start-job :job "k" :unit nil :spec spec :hears []}])]
      (is (= :conductor-job-active (refusal s {:command :wake-conductor :by :person}))
          "a conductor job already runs"))))

(deftest a-turn-spec-may-leave-its-executor-to-the-runner
  (let [s (steps d/empty-state [{:command :open-unit :unit "u" :project "p" :goal "g" :session-cwd "/w"}])]
    (is (nil? (refusal s {:command :start-job :job "t" :unit "u" :spec {:instructions "go"}}))
        "no executor named: the runner's default runs it")
    (is (= :job-needs-instructions (refusal s {:command :start-job :job "t" :unit "u" :spec {:executor :fake}}))
        "but never a job with nothing to do")
    (is (= :job-needs-instructions (refusal s {:command :start-job :job "t" :unit "u"
                                                :spec {:executor "fake" :instructions "go"}}))
        "an executor that is named is named as a keyword")))

;; ── loops: a review loop's stream, and the workstream's review claim ──────────

(def ^:private a-loop
  {:command :open-loop :loop {:id "review-1" :project "nido" :ws "nido/ws-1" :kind :diff-review
                              :target {:base "main"} :started-at "t0"}})

(deftest a-loop-holds-what-it-emits-until-it-ends
  (let [[s events] (run [a-loop
                         {:command :append-record :record {:kind :phase-started :phase :stack} :after 0}
                         {:command :append-record :record {:kind :phase-finished :phase :stack} :after 1}])]
    (is (= {:project "nido" :loop (:loop a-loop) :status :running :closed? false :asking? false
            :record-count 2 :record-newest {:phase-started 1 :phase-finished 2}}
           (d/summary s)))
    (is (= s (d/fold events)))
    (testing "a loop admits nothing but its own commands"
      (doseq [c [{:command :open-unit :unit "x" :project "nido" :goal "g"}
                 {:command :take-review-claim :loop "r" :kind :diff-review :now 1 :lease-ms 10}
                 {:command :create-workstream :identity id*}
                 a-journal a-loop]]
        (is (= :not-a-loop-command (refusal s c)) (pr-str (:command c)))))
    (let [[ended] (d/step s {:command :end-loop :status :converged :at "t1"})]
      (is (= {:status :converged :at "t1"} (:loop-end ended)))
      (is (= [:converged true "t1"] ((juxt :status :closed? :ended-at) (d/summary ended))))
      (is (= :loop-is-over (refusal ended {:command :append-record :record {:kind :x} :after 2})))
      (is (= :loop-is-over (refusal ended {:command :end-loop :status :converged}))))))

(deftest a-live-loop-names-its-workstream
  (is (= :loop-needs-a-workstream (refusal d/empty-state (update a-loop :loop dissoc :ws))))
  (is (= :loop-needs-a-kind (refusal d/empty-state (assoc-in a-loop [:loop :kind] :other))))
  (is (= :stream-not-empty (refusal (first (run two-units)) a-loop)))
  (is (= :not-a-loop (refusal (first (run two-units)) {:command :end-loop :status :x}))))

(deftest an-old-loop-is-imported-whole-in-one-command
  (let [c {:command :import-loop
           :loop {:id "design-loop-1" :project "nido" :kind :design-round :target {:seq 3}}
           :records [{:kind :round-finished :n 1} {:kind :round-finished :n 2}]
           :status :converged :at "t9"}
        [s events refused] (d/step d/empty-state c)]
    (is (nil? refused) "an imported loop may name no workstream")
    (is (= [:loop-opened :record-appended :record-appended :loop-ended] (map :event events)))
    (is (= 2 (d/record-count s)))
    (is (true? (get-in s [:loop :imported?])))
    (is (= s (d/fold events)))
    (is (some? (refusal s c)) "importing again adds nothing")))

(defn- claimable [] (first (run [{:command :create-workstream :identity id*}])))

(deftest a-review-claim-holds-until-it-is-released-or-lapses
  (let [take (fn [run-id kind target now]
               {:command :take-review-claim :loop run-id :kind kind :target target :now now :lease-ms 100})
        [s] (d/step (claimable) (take "r1" :diff-review {:base "main"} 1000))
        claim {:loop "r1" :kind :diff-review :target {:base "main"} :lease-until 1100}]
    (is (= claim (d/review-claim s)))
    (is (= (d/review-claim s) (:review-claim (d/summary s))))
    (testing "a taker of the same work is answered with the holder; any other is refused"
      (is (= {:reason :claim-held :holder claim :same-work? true}
             (nth (d/step s (take "r2" :diff-review {:base "main"} 1050)) 2)))
      (is (false? (:same-work? (nth (d/step s (take "r2" :diff-review {:base "other"} 1050)) 2))))
      (is (false? (:same-work? (nth (d/step s (take "r2" :design-round {:base "main"} 1050)) 2)))))
    (testing "the holder taking it again is granted it, as a renewal"
      (is (= [{:event :review-claim-renewed :lease-until 1150}]
             (second (d/step s (take "r1" :diff-review {:base "main"} 1050))))))
    (testing "a renewal is granted only its holder, and leaves the claim as it was taken: the lease is control's"
      (let [[s2 es] (d/step s {:command :renew-review-claim :loop "r1" :now 1090 :lease-ms 100})]
        (is (= [{:event :review-claim-renewed :lease-until 1190}] es))
        (is (= claim (d/review-claim s2))))
      (is (= :claim-not-held (refusal s {:command :renew-review-claim :loop "r2" :now 1090 :lease-ms 100}))))
    (testing "no time ends it: past its lease it still holds, its holder is granted it again and no other takes it"
      (is (= claim (d/review-claim s)))
      (is (= [{:event :review-claim-renewed :lease-until 5100}]
             (second (d/step s {:command :renew-review-claim :loop "r1" :now 5000 :lease-ms 100}))))
      (is (= :claim-held (refusal s (take "r2" :design-round {:seq 4} 5000)))))
    (testing "only its holder releases it"
      (is (= :claim-not-held (refusal s {:command :release-review-claim :loop "r2"})))
      (is (nil? (:review-claim (first (d/step s {:command :release-review-claim :loop "r1"}))))))
    (is (= :no-such-workstream (refusal d/empty-state (take "r1" :diff-review nil 1))))
    (is (= :claim-needs-the-time (refusal (claimable) (dissoc (take "r1" :diff-review nil 1) :now))))))

(deftest a-claim-lapses-by-the-lease-control-stamps-once-it-has-passed
  (let [[s] (d/step (claimable) {:command :take-review-claim :loop "r1" :kind :diff-review :target nil
                                 :now 1000 :lease-ms 100})
        lapse (fn [& {:as more}]
                (merge {:command :lapse-review-claim :loop "r1" :until 1100
                        :lease {:loop "r1" :until 1100} :now 1200}
                       more))]
    (testing "accepted for the holder's lease, once passed"
      (let [[s2 es refused] (d/step s (lapse))]
        (is (nil? refused))
        (is (= [{:event :review-claim-lapsed :loop "r1" :lease-until 1100}] es))
        (is (nil? (d/review-claim s2)) "the claim is gone")
        (is (nil? (refusal s2 {:command :take-review-claim :loop "r2" :kind :diff-review :target nil
                               :now 1200 :lease-ms 100}))
            "and another run may take it")
        (is (= s2 (d/fold (into (second (run [{:command :create-workstream :identity id*}
                                               {:command :take-review-claim :loop "r1" :kind :diff-review
                                                :target nil :now 1000 :lease-ms 100}]))
                                es)))
            "what it emits folds to the state it decided")))
    (testing "refused"
      (is (= :lapse-needs-a-loop-and-lease (refusal s (lapse :loop nil))))
      (is (= :lapse-needs-a-loop-and-lease (refusal s (lapse :until nil))))
      (is (= :lapse-needs-a-loop-and-lease (refusal s (lapse :now nil))))
      (is (= :claim-not-held (refusal s (lapse :loop "r2" :lease {:loop "r2" :until 1100})))
          "a lease of another run than the one holding it")
      (is (= :claim-not-held (refusal (claimable) (lapse))) "no claim held")
      (is (= :claim-not-held (refusal (first (d/step s {:command :release-review-claim :loop "r1"})) (lapse)))
          "a claim released meanwhile")
      (is (= {:reason :lease-renewed :lease {:loop "r1" :until 1190}}
             (nth (d/step s (lapse :lease {:loop "r1" :until 1190})) 2))
          "a lease renewed after the lapse was posted")
      (is (= :lease-renewed (refusal s (lapse :lease nil))) "control holding no lease for it")
      (is (= {:reason :lease-not-passed :until 1100} (nth (d/step s (lapse :now 1099)) 2)))
      (is (nil? (refusal s (lapse :now 1100))) "a lease ends at its until"))))

(deftest a-generation-is-opened-by-no-command
  (is (= :unknown-command
         (refusal (claimable) {:command :open-generation :after 0 :row {:kind :generation :at "a" :ext "edn"}
                               :content "{}" :now 1}))))

(deftest an-append-under-a-claim-is-taken-only-from-its-holder
  ;; the fence and the write are one step: a review whose claim lapsed and was taken by another is
  ;; refused, so an older review's entry never lands after a newer one's
  (let [row    {:kind :note :at "a" :ext "md"}
        append (fn [holding] {:command :append-entry :after 0 :row row :content "x" :holding holding})
        [s]    (d/step (claimable) {:command :take-review-claim :loop "r1" :kind :diff-review
                                    :target {:base "b"} :now 1000 :lease-ms 100})]
    (is (= [:entry-appended] (map :event (second (d/step s (append "r1"))))) "its holder appends")
    (is (= :claim-not-held (refusal s (append "r0"))) "a run that does not hold it is refused")
    (is (= :claim-not-held (refusal (claimable) (append "r1"))) "and so is any run while no claim holds")
    (let [[lapsed] (d/step s {:command :lapse-review-claim :loop "r1" :until 1100 :lease {:loop "r1" :until 1100}
                              :now 1200})
          [taken]  (d/step lapsed {:command :take-review-claim :loop "r2" :kind :diff-review
                                   :target {:base "b"} :now 1200 :lease-ms 100})]
      (is (= {:reason :claim-not-held :holder {:loop "r2" :kind :diff-review :target {:base "b"} :lease-until 1300}}
             (nth (d/step taken (append "r1")) 2))
          "a stale holder, its claim lapsed and taken by another, is refused, naming the holder")
      (is (= [:entry-appended] (map :event (second (d/step taken (append "r2")))))))
    (is (= [:entry-appended] (map :event (second (d/step s (dissoc (append "r1") :holding)))))
        "an append that names no claim is decided as before")))

;; ── client Jobs: opened under an Owner, ended with it ───────────────────────

(defn- open-job [id owner & {:as more}]
  (merge {:command :open-job :job id :type :review-judge :owner owner :budget-ms 60000
          :spec {} :now 1000}
         more))

(def ^:private ws-owner {:kind :workstream :id "nido/ws-1"})

(def ^:private ws-born
  "A workstream whose identity is committed: the only stream a :workstream Owner is held on."
  (assoc d/empty-state :identity {:project :nido :created-at "2026-12-10T00:00:00Z"}))

(defn- opened-admitted
  "The state after `ids` are opened under `ws-owner` and admitted."
  [& ids]
  (steps ws-born (mapcat (fn [id] [(open-job id ws-owner)
                                         {:command :admit-job :job id :now 1001}])
                               ids)))

(deftest a-client-job-is-opened-under-an-owner-it-names
  (let [[s es] (d/step ws-born (open-job "j1" ws-owner))
        t      (get-in s [:jobs "j1"])]
    (is (= [:job-opened] (mapv :event es)))
    (is (= {:owner ws-owner :type :review-judge :status :running :unit nil}
           (select-keys t [:owner :type :status :unit])))
    (is (= :pending (get-in t [:machine :state])) "it waits for the dispatcher")
    (is (= {:budget 60000} (get-in t [:machine :timeouts])) "its budget is its own")
    (is (empty? (#'d/active-jobs s nil)) "a client Job is no conductor's work"))
  (testing "refused"
    (is (= :open-needs-a-clock (refusal ws-born (dissoc (open-job "j" ws-owner) :now))))
    (is (= :job-needs-a-budget (refusal ws-born (open-job "j" ws-owner :budget-ms nil))))
    (is (= :job-needs-a-type (refusal ws-born (open-job "j" ws-owner :type nil))))
    (is (= :owner-not-held (refusal d/empty-state (open-job "j" {:kind :person :id "x"}))))
    (is (= :no-such-owner (refusal d/empty-state (open-job "j" {:kind :job :id "nope"}))))
    (is (= :owner-not-held (refusal d/empty-state (open-job "j" ws-owner)))
        "a workstream is no Owner until its identity is committed")
    (is (= :owner-not-held (refusal ws-born (open-job "j" ws-owner :stream "nido/ws-other")))
        "nor is one the Job is not opened on")
    (is (= :owner-not-held (refusal ws-born (open-job "j" {:kind :unit-of-work :id "nido/ws-1"}))))
    (is (= :job-exists (refusal (opened-admitted "j") (open-job "j" ws-owner))))
    (is (= :owner-ended
           (refusal (steps (opened-admitted "p") [{:command :record-outcome :job "p" :attempt 1
                                                   :outcome :completed}])
                    (open-job "c" {:kind :job :id "p"})))
        "nothing is opened under an Owner that has ended")))

(deftest a-client-job-cannot-ask
  (is (= :client-job-cannot-ask
         (refusal (opened-admitted "j") {:command :record-outcome :job "j" :attempt 1 :outcome :asked
                                         :ask ready}))))

(deftest a-client-job-ends-with-its-owner-and-so-does-what-it-owns
  (let [s  (steps (opened-admitted "p")
                  [(open-job "c" {:kind :job :id "p"}) {:command :admit-job :job "c" :now 1002}
                   (open-job "g" {:kind :job :id "c"})
                   (open-job "other" ws-owner)])
        [s2 es] (d/step s {:command :record-outcome :job "p" :attempt 1 :outcome :failed})]
    (is (= [["p" nil] ["c" :owner-ended] ["g" :owner-ended]]
           (for [e es :when (= :job-ended (:event e))] [(:job e) (get-in e [:detail :reason])]))
        "its children, then theirs, in the same commit")
    (is (= :cancelled (get-in s2 [:jobs "c" :status])))
    (is (= :cancelled (get-in s2 [:jobs "g" :status])) "a pending child too")
    (is (= :running (get-in s2 [:jobs "other" :status])) "a sibling another owns runs on")))

(deftest a-job-a-hold-cancels-ends-what-it-owns
  (let [s (steps ws-born (conj (vec two-units)
                               {:command :start-job :job "t1" :unit "brian" :spec spec :now 1000}
                               {:command :admit-job :job "t1" :now 1001}
                               (open-job "c" {:kind :job :id "t1"} :now 1002)))
        [s2 es] (d/step s {:command :hold-unit :unit "brian" :now 5000})]
    (is (= :cancelled (get-in s2 [:jobs "t1" :status])))
    (is (= [["c" :owner-ended]]
           (for [e es :when (= :job-ended (:event e))] [(:job e) (get-in e [:detail :reason])]))
        "a Job a hold ends is an ended Owner as much as one a :job-ended ends")
    (is (= :cancelled (get-in s2 [:jobs "c" :status])))
    (is (= 5000 (get-in s2 [:jobs "t1" :machine :admissions 0 :to]))
        "the takeover closes the Job's admission at the hold's commit, not at its start")))

(deftest a-workstream-s-close-ends-the-jobs-it-owns
  (let [s (opened-admitted "j")
        [s2 es] (d/step s {:command :close-workstream :at "t"})]
    (is (seq es))
    (do
      (is (= :cancelled (get-in s2 [:jobs "j" :status])))
      (is (= {:reason :owner-ended} (:detail (first (filter #(= "j" (:job %)) es))))))))

;; ── a Session's service Jobs ────────────────────────────────────────────────

(def ^:private session-k "session:nido/inst-1")
(def ^:private session-owner {:kind :session :id session-k})

(def ^:private session-opened
  (steps d/empty-state [{:command :open-session
                         :session {:id session-k :project "nido" :instance-id "inst-1"}}]))

(defn- service-job-of [id session]
  {:command :open-job :job id :type :service/pg :owner {:kind :session :id session} :spec {} :now 1000})

(defn- service-job [id] (service-job-of id session-k))

(deftest a-sessions-service-job-is-budgetless-and-admitted-as-it-opens
  (let [[s es] (d/step session-opened (service-job "pg"))
        t      (get-in s [:jobs "pg"])]
    (is (= [:job-opened :job-admitted] (mapv :event es)) "it requests nothing, so nothing waits")
    (is (= {:until :session-down} (get-in t [:machine :timeouts])) "no clock: it runs until its Session goes down")
    (is (= [] (get-in t [:machine :requests])))
    (is (= :running (get-in t [:machine :state])))
    (is (nil? (job/expired (:machine t) Long/MAX_VALUE)) "no Job clock ever runs out on it"))
  (testing "refused"
    (is (= :service-job-has-no-budget (refusal session-opened (assoc (service-job "pg") :budget-ms 1000))))
    (is (= :service-job-takes-no-exclusive (refusal session-opened (assoc (service-job "pg") :type :landing)))
        "a landing takes the merge lane whoever opens it")
    (is (= :owner-not-held (refusal session-opened (open-job "j" ws-owner)))
        "a Session's stream holds its service Jobs alone")
    (is (= :owner-not-held (refusal session-opened (service-job-of "pg" "session:nido/other")))
        "and only those of its own Session")
    (is (= :owner-not-held (refusal d/empty-state (service-job "pg")))
        "nothing is owned by a Session not recorded")
    (is (= :stream-not-empty (refusal session-opened {:command :open-session
                                                      :session {:id session-k :project "nido"
                                                                :instance-id "inst-1"}})))
    (is (= :not-a-session-command (refusal session-opened {:command :close-workstream :at "t"})))))

(deftest a-sessions-down-is-committed-without-ending-its-owner
  (let [s        (steps session-opened [(service-job "pg")])
        [s2 es]  (d/step s {:command :commit-session-down :now 2000})]
    (is (= [:session-down :session-accounted] (mapv :event es)))
    (is (= {:event :session-down :at 2000} (first es)))
    (is (= 2000 (:down-at s2)))
    (is (= :running (get-in s2 [:jobs "pg" :status])) "its service Jobs are the reaper's to end")
    (is (= [:job-opened :job-admitted] (mapv :event (second (d/step s2 (assoc (service-job "pg2") :now 3000)))))
        "the Session's Owner stays held: its next bring-up opens Jobs under it again")
    (is (= :not-a-session (refusal d/empty-state {:command :commit-session-down :now 1})))))

(deftest a-service-job-gone-with-no-exit-is-recorded-so
  (let [s (steps session-opened [(service-job "pg")
                                 {:command :record-attempt :job "pg" :attempt 1 :enclosure "e"
                                  :bound {:session session-k} :now 1001}])
        [s2] (d/step s {:command :record-outcome :job "pg" :attempt 1 :outcome :failed
                        :detail {:reason :service-exited} :exit {:unrecorded true} :now 1500})]
    (is (= :failed (get-in s2 [:jobs "pg" :machine :state])))
    (is (= {:unrecorded true} (get-in s2 [:jobs "pg" :machine :attempts 0 :exit])))
    (let [[s3] (d/step s {:command :record-outcome :job "pg" :attempt 1 :outcome :failed
                          :exit {:code 3} :now 1500})]
      (is (= {:code 3} (get-in s3 [:jobs "pg" :machine :attempts 0 :exit])) "or with the code it exited with"))))

(deftest a-client-job-s-attempt-is-recorded-on-a-unit-of-work-too
  ;; A UnitOfWork's Attempts are recorded before they start, as a workstream's are.
  (let [uow (assoc d/empty-state :unit-of-work {:id "nido/u"})
        s   (steps uow [(open-job "j" {:kind :unit-of-work :id "nido/u"})
                        {:command :admit-job :job "j" :now 1001}])
        [_ es r] (d/step s {:command :record-attempt :job "j" :attempt 1 :enclosure "e"
                            :bound {:launcher {:host "h" :pid 1}} :now 1002})]
    (is (nil? r))
    (is (= [:attempt-recorded] (mapv :event es)))))

;; ── its clutch's operator ───────────────────────────────────────────────────

(def ^:private operator-k "operator:clutch")
(def ^:private operator-owner {:kind :operator :id operator-k})

(def ^:private operator-opened
  (steps d/empty-state [{:command :open-operator :operator {:id operator-k} :now 500}]))

(deftest its-clutchs-operator-is-recorded-once-and-owns-a-persons-jobs
  (is (= {:id operator-k :at 500} (:operator-stream operator-opened)))
  (testing "a Job a person's verb opens in no Job is owned by the operator, budgeted and dispatched"
    (let [[s es] (d/step operator-opened (open-job "t" operator-owner))]
      (is (= [:job-opened] (mapv :event es)) "it waits for the dispatcher, as any budgeted Job does")
      (is (= :pending (get-in s [:jobs "t" :machine :state])))
      (let [[s2 es2] (d/step s {:command :admit-job :job "t" :now 1001})]
        (is (= [:job-admitted] (mapv :event es2)))
        (is (= :running (get-in s2 [:jobs "t" :machine :state])))
        (testing "and what runs inside it opens its own Jobs under it"
          (is (nil? (refusal s2 (open-job "child" {:kind :job :id "t"}))))))))
  (testing "refused"
    (is (= :stream-not-empty (refusal operator-opened {:command :open-operator :operator {:id operator-k}})))
    (is (= :operator-needs-an-id (refusal d/empty-state {:command :open-operator :operator {}})))
    (is (= :owner-not-held (refusal d/empty-state (open-job "t" operator-owner)))
        "nothing is owned by an operator not recorded")
    (is (= :owner-not-held (refusal operator-opened (open-job "t" ws-owner)))
        "the operator's stream holds its own Jobs alone")
    (is (= :owner-not-held (refusal operator-opened (open-job "t" {:kind :operator :id "operator:other"}))))
    (is (= :not-an-operator-command (refusal operator-opened {:command :close-workstream :at "t"})))))


;; ── AccountingRows: one per terminal Job, one per Session down ─────────────

(defn- accounted [es] (for [e es :when (= :job-accounted (:event e))] e))

(deftest a-terminal-job-yields-one-accounting-row-in-the-commit-that-ends-it
  (let [s (steps (opened-admitted "p")
                 [(open-job "c" {:kind :job :id "p"}) {:command :admit-job :job "c" :now 1002}])
        measured {:tokens {"claude-x" {:input 10 :output 5}} :usage {:mem-peak {:value 7 :partial false}}}
        [s2 es] (d/step s {:command :record-outcome :job "p" :attempt 1 :outcome :failed
                           :now 5000 :measured measured})
        rows (into {} (map (juxt :job :row)) (accounted es))]
    (is (= #{"p" "c"} (set (keys rows))) "the Job, and the child its end cancelled, each once")
    (is (= {:job "p" :type :review-judge :outcome :failed :attempts 1
            :conversations {"p/1" {"claude-x" {:input 10 :output 5}}} :usage {:mem-peak {:value 7 :partial false}}}
           (select-keys (rows "p") [:job :type :outcome :attempts :conversations :usage]))
        "the command's measurements are the ended Attempt's, under the name of an Attempt that recorded no conversation")
    (is (= {"claude-x" {:input 10 :output 5}} (job/row-tokens (rows "p"))))
    (is (= [ws-owner] (:owners (rows "p"))))
    (is (= [{:kind :job :id "p"} ws-owner] (:owners (rows "c"))) "a child's owner chain runs up to its stream's")
    (is (= {} (:conversations (rows "c"))) "a Job cancelled beside it carries what the core alone knows")
    (is (= 3999 (:running-ms (rows "p"))) "admitted at 1001, ended at 5000")
    (testing "a Job already terminal is never accounted again"
      (let [[_ es3] (d/step s2 {:command :record-outcome :job "p" :attempt 1 :outcome :failed :now 6000})]
        (is (empty? (accounted es3)))))))

(deftest every-attempts-meter-is-on-the-row-by-its-conversation
  (let [s (steps (opened-admitted "j")
                 [{:command :record-attempt :job "j" :attempt 1 :enclosure "e1" :now 1100 :bound {:launcher {:pid 1}}
                   :executor-state {:conversation "conv-a"}}])
        [s2 es] (d/step s {:command :record-outcome :job "j" :attempt 1 :outcome :failed :now 3000
                           :measured {:tokens {"m" {:input 4}} :usage {:mem-peak {:value 9 :partial false}}}})
        row (:row (first (accounted es)))]
    (is (= [:job-ended :attempt-metered :job-accounted :jobs-settled] (mapv :event es))
        "its row folded, then the Job settled")
    (is (= {"conv-a" {"m" {:input 4}}} (:conversations row))
        "counted under the conversation its executor recorded")
    (is (= {:mem-peak {:value 9 :partial false}} (:usage row)))
    (is (= {"conv-a" {"m" {:input 4}}} (get-in (first (accounted es)) [:row :conversations])))
    (is (= 1 (count (get-in s2 [:jobs "j" :meters]))))))

(deftest a-meter-after-the-row-amends-it-rather-than-being-lost
  (let [s (steps (opened-admitted "p")
                 [(open-job "c" {:kind :job :id "p"}) {:command :admit-job :job "c" :now 1002}])
        [s2 es] (d/step s {:command :record-outcome :job "p" :attempt 1 :outcome :failed :now 5000})
        c-row (:row (first (filter #(= "c" (:job %)) (accounted es))))]
    (is (= {} (:conversations c-row)) "its owner's end cancelled it, its process still running")
    (testing "its Attempt's process exits later and reports what it spent"
      (let [[_ es2] (d/step s2 {:command :record-outcome :job "c" :attempt 1 :outcome :failed :now 7000
                                :measured {:conversation "conv-c" :tokens {"m" {:output 6}}}})]
        (is (= [:attempt-metered :job-metered] (mapv :event es2))
            "the reaper ended its Attempt with its owner, so the outcome is refused and the meter kept")
        (is (empty? (accounted es2)) "still one row per Job")
        (is (= {"conv-c" {"m" {:output 6}}} (:conversations (last es2))))
        (is (= {"conv-c" {"m" {:output 6}}}
               (:conversations (job/metered-row c-row (last es2))))
            "which the store applies to the row it keeps")))))

(deftest a-review-loops-job-names-its-loop-on-the-row
  (let [review {:loop "run-1" :round 2 :role :review-judge :attempt :relaunch}
        s (steps ws-born [(open-job "j" ws-owner :review (assoc review :stage :design))
                                {:command :admit-job :job "j" :now 1001}])
        [_ es] (d/step s {:command :record-outcome :job "j" :attempt 1 :outcome :failed :now 2000})]
    (is (= review (:review (:row (first (accounted es)))))
        "the loop, round, role and attempt its opener named, nothing else")))

(deftest an-operator-day-is-accounted-once-it-is-over
  (let [day-end 1765324800000 ; 2025-12-10T00:00Z, the end of 2025-12-09
        cmd {:command :account-operator-day :day "2025-12-09" :clutch "mothership"
             :measured {:conversations {"conv-o" {"m" {:input 2}}}}}
        [s es] (d/step operator-opened (assoc cmd :now day-end))
        row (:row (first es))]
    (is (= [:operator-day-accounted] (mapv :event es)))
    (is (= day-end (:at (first es))) "it ended when the day did")
    (is (= {:operator "mothership" :day "2025-12-09" :type :operator
            :owners [{:kind :operator :id "mothership"}]
            :conversations {"conv-o" {"m" {:input 2}}} :usage {}}
           row))
    (is (= :operator-day-accounted (refusal s (assoc cmd :now (+ day-end 5)))) "one row a day")
    (is (= :operator-day-not-over (refusal operator-opened (assoc cmd :now (dec day-end)))))
    (is (= :not-an-operator (refusal d/empty-state (assoc cmd :now day-end))))
    (is (= :operator-day-needs-a-day (refusal operator-opened (assoc cmd :day "yesterday" :now day-end))))))

(deftest a-starved-wait-is-on-the-row
  (let [s (steps ws-born [(open-job "j" ws-owner)
                                {:command :starve-job :job "j" :now 1100}
                                {:command :admit-job :job "j" :now 2100}])
        [_ es] (d/step s {:command :record-outcome :job "j" :attempt 1 :outcome :failed :now 3000})]
    (is (= {:starved-ms 1000 :queue-ms 1100}
           (select-keys (:row (first (accounted es))) [:starved-ms :queue-ms])))))

(deftest a-sessions-down-yields-its-sessions-row
  (let [s       (steps session-opened [(service-job "pg")])
        [_ es]  (d/step s {:command :commit-session-down :now 4000
                           :measured {:conversations {"conv-1" {"m" {:output 3}}}}})
        row     (:row (first (filter #(= :session-accounted (:event %)) es)))]
    (is (= {:session session-k :type :session :owners [session-owner]
            :conversations {"conv-1" {"m" {:output 3}}} :running-ms 3000}
           (select-keys row [:session :type :owners :conversations :running-ms]))
        "up from its first service Job's opening to the down")))

(deftest a-core-job-whose-clock-ran-out-is-aborted-not-cancelled
  (let [s (steps ws-born (conj (vec two-units)
                               {:command :start-job :job "t1" :unit "brian" :spec spec :now 1000}
                               {:command :admit-job :job "t1" :now 1001}))
        [s2] (d/step s {:command :record-outcome :job "t1" :attempt 1 :outcome :cancelled
                        :detail {:reason :deadline} :launched {:ended :clock :clock :start-to-close}
                        :now 2000})]
    (is (= :aborted (get-in s2 [:jobs "t1" :machine :state]))
        "the launcher's clock Outcome reaches the machine of a Job the core executes too")
    (is (empty? (d/violations s2)))))

(deftest a-reader-is-served-every-job-without-what-its-executor-runs
  (let [st {:jobs {"j" {:id "j" :status :running
                        :spec {:executor :claude :cwd "/w" :rebase-onto "main" :job-type :agent
                               :instructions "a long prompt" :argv ["claude" "-p"] :mcp-servers {:x 1}}}
                   "k" {:id "k" :status :completed}}
            :units {"u" {:id "u" :first-job {:spec {:instructions "kept"}}}}}
        s  (d/served st)]
    (is (= {:executor :claude :cwd "/w" :rebase-onto "main" :job-type :agent}
           (get-in s [:jobs "j" :spec])))
    (is (= (get-in st [:jobs "k"]) (get-in s [:jobs "k"])) "a job with no spec is as it was")
    (is (= (:units st) (:units s)) "every other field is as the core holds it")
    (is (= {} (d/served {})) "a state with no jobs is itself")
    (is (= {:jobs {"n" {:id "n" :spec nil}}} (d/served {:jobs {"n" {:id "n" :spec nil}}}))
        "a job with no spec map is as it was")))

(deftest a-conductor-reads-live-jobs-what-its-inbox-names-and-the-newest-ended-of-each-unit
  (let [ended (fn [id unit n] [id {:id id :unit unit :status :completed :started n :detail {:summary id}}])
        st    {:jobs  (into {} (concat (for [n (range 6)] (ended (str "u-" n) "u" n))
                                       (for [n (range 5)] (ended (str "c-" n) nil (+ 10 n)))
                                       (for [n (range 4)] [(str "k-" n) {:id (str "k-" n) :owner {:kind :review} :status :completed :started (+ 30 n)}])
                                       [["u-run" {:id "u-run" :unit "u" :status :running :started 20}]
                                        ["v-0" {:id "v-0" :unit "v" :status :failed :started 21}]
                                        ["c-now" {:id "c-now" :status :running :started 40 :hears [{:kind :job-ended :job "u-1"}]}]]))
               :inbox {"i1" {:kind :job-ended :unit "u" :job "u-0" :outcome :completed}}}
        v     (d/conductor-view st)]
    (is (= #{"u-run" "u-0" "u-1" "u-5" "u-4" "u-3" "c-4" "c-3" "c-2" "v-0" "c-now" "k-3" "k-2" "k-1"}
           (set (keys (:jobs v))))
        "a client job never crowds out the conductor's own; what the running turn hears is kept")
    (is (= {"u" 1 nil 2 :clients 1} (:earlier-jobs v)) "what it leaves out it counts, by unit")
    (is (= (d/served {:jobs {"a" {:id "a" :status :completed :started 0}}})
           (d/conductor-view {:jobs {"a" {:id "a" :status :completed :started 0}}}))
        "a state with nothing to cut is the served state, no count")))

(deftest who-of-a-session-is-up-is-read-off-its-members-and-its-service-jobs
  ;; States as a core older than :serving serves them: without it, so read off the Jobs themselves.
  (let [st (fn [& {:as m}] (merge {:session-stream {:id "session:p/i"}} m))
        up d/session-members-up]
    (is (= #{"lite"} (up (st :members {"lite" {:lite? true}}))) "a member that runs no service, while it is one")
    (is (= #{"s"} (up (st :members {"s" {:nrepl-port 7001}}
                          :jobs {"j" {:status :running :machine {:opened-at 10}}})))
        "a serving member while a service Job of its Session runs")
    (is (= #{} (up (st :members {"s" {:nrepl-port 7001}}
                       :jobs {"j" {:status :failed :machine {:opened-at 10}}})))
        "and not once the reaper ended it")
    (is (= #{} (up (st :members {"s" {:nrepl-port 7001}} :down-at 20
                       :jobs {"j" {:status :running :machine {:opened-at 10}}})))
        "nor on a Job opened before the latest down")
    (is (= #{} (up (st :members {"s" {:nrepl-port 7001}}))) "a Session that never opened a Job cannot say")
    (is (= #{"s"} (up (st :members {"s" {:nrepl-port 7001}}) (constantly true)))
        "unless the probe it is given says so")
    (is (= #{} (up (st :members {"s" {:nrepl-port 7001}}
                       :jobs {"repl" {:status :failed :machine {:opened-at 10} :spec {:service "repl"}}
                              "pg"   {:status :running :machine {:opened-at 10} :spec {:service "pg"}}})))
        "a session's own Postgres still running never says it is up: its JVM died")))

(defn- serving-scan
  "The ids of the Jobs of Session state `st` that serve, worked out of them all: today's rule written
   out, sharing nothing with the fold that keeps :serving."
  [st]
  (set (for [[id t] (:jobs st)
             :when (and (not (#{:completed :failed :cancelled} (:status t)))
                        (not= "pg" (str (get-in t [:spec :service])))
                        (> (or (get-in t [:machine :opened-at]) 0) (or (:down-at st) 0)))]
         id)))

(defn- up-scan
  "Who of Session state `st` is up, by `serving-scan`; `probe` answers for a Session with no Job."
  [st probe]
  (set (for [[n m] (:members st)
             :when (cond (:lite? m)       true
                         (seq (:jobs st)) (seq (serving-scan st))
                         probe            (probe m)
                         :else            false)]
         n)))

(defn- service [id svc now]
  (assoc (service-job id) :spec {:service svc} :now now))

(defn- ends [id now]
  {:command :record-outcome :job id :attempt 1 :outcome :failed :exit {:unrecorded true} :now now})

(deftest a-session-keeps-which-of-its-jobs-serve
  (let [joined  (steps session-opened
                       [{:command :record-session-member :name "s" :member {:nrepl-port 7001} :now 1}
                        {:command :record-session-member :name "lite" :member {:lite? true} :now 1}])
        up      (steps joined [(service "pg" "pg" 10) (service "repl" "repl" 11) (service "app" "app" 12)])
        one     (steps up [(ends "repl" 20)])
        none    (steps one [(ends "app" 21)])
        downed  (steps up [{:command :commit-session-down :now 30}])
        again   (steps downed [(service "repl2" "repl" 31)])]
    (testing "a Session that never opened a Job: nothing serves, so the probe answers for its members"
      (is (= #{} (:serving joined)))
      (is (= #{"lite"} (d/session-members-up joined)))
      (is (= #{"lite" "s"} (d/session-members-up joined (constantly true)))))
    (testing "its services serve, its database does not"
      (is (= #{"repl" "app"} (:serving up)))
      (is (= #{"lite" "s"} (d/session-members-up up (constantly false))) "and no probe is asked"))
    (testing "one of two ended: the other still serves"
      (is (= #{"app"} (:serving one)))
      (is (= #{"lite" "s"} (d/session-members-up one))))
    (testing "its database alone left running says nobody is up"
      (is (= #{} (:serving none)))
      (is (= :running (get-in none [:jobs "pg" :status])))
      (is (= #{"lite"} (d/session-members-up none (constantly true)))))
    (testing "a down leaves nothing serving, though its Jobs have yet to end; a start after it serves"
      (is (= #{} (:serving downed)))
      (is (= :running (get-in downed [:jobs "app" :status])))
      (is (= #{"repl2"} (:serving again)))
      (is (= #{"repl2"} (:serving (steps again [(ends "app" 32)]))) "an older Job's late end takes nothing"))
    (testing "no other stream's state holds it, whatever its Jobs do"
      (let [ws (steps ws-born [(open-job "j" ws-owner) {:command :admit-job :job "j" :now 1001}])]
        (is (not (contains? ws :serving)))
        (is (not (contains? (steps ws [(assoc (ends "j" 1002) :outcome :completed)]) :serving)))))))

(def ^:private gen-session-move
  "One move on a Session, and how far the clock moved before it: not at all, forward or back."
  (gen/tuple (gen/frequency [[5 (gen/tuple (gen/return :open) (gen/elements ["pg" "repl" "app"]))]
                             [4 (gen/tuple (gen/return :end) gen/nat (gen/elements [:completed :failed :cancelled]))]
                             [2 (gen/tuple (gen/return :attempt) gen/nat)]
                             [3 (gen/tuple (gen/return :down))]
                             [2 (gen/tuple (gen/return :join) (gen/elements ["a" "b" "c"]) gen/boolean)]
                             [1 (gen/tuple (gen/return :leave) (gen/elements ["a" "b" "c"]))]])
             (gen/elements [0 0 1 3 -1 -4])))

(defn- session-command
  "The command `move` is on Session state `st` at `now`, the `i`th of its history; nil when it names a
   Job and none runs."
  [st i [op x y] now]
  (let [running (sort (keep (fn [[id t]] (when (= :running (:status t)) id)) (:jobs st)))
        job     (when (and (#{:end :attempt} op) (seq running)) (nth running (mod x (count running))))]
    (case op
      :open    (service (str "j" i) x now)
      :end     (when job (assoc (ends job now) :outcome y))
      :attempt (when job {:command :record-attempt :job job :attempt 1 :enclosure (str "e" i)
                          :bound {:session session-k} :now now})
      :down    {:command :commit-session-down :now now}
      :join    {:command :record-session-member :name x :member (if y {:lite? true} {:nrepl-port 7001}) :now now}
      :leave   {:command :record-session-member-left :name x :now now})))

(defn- session-met
  "What of the clock's odd turns `command` meets on Session state `st`: a down in the millisecond a
   serving Job opened, one at an earlier time than a serving Job's opening."
  [st {:keys [command now]}]
  (when (= :commit-session-down command)
    (let [opened (map #(get-in st [:jobs % :machine :opened-at]) (serving-scan st))]
      (cond-> #{}
        (some #(= now %) opened) (conj :down-in-the-same-ms)
        (some #(< now %) opened) (conj :down-after-the-clock-stepped-back)))))

(defn- serving-as-scanned
  "The property that, folding a random Session's events with `evolve` one at a time, each state holds
   :serving, equal to `serving-scan`, and answers who is up as `up-scan` does whatever the probe says.
   `met`, an atom, counts what `session-met` found."
  [evolve met]
  (let [agrees? (fn [st]
                  (and (contains? st :serving)
                       (= (serving-scan st) (:serving st))
                       (= (up-scan st nil) (d/session-members-up st))
                       (every? #(= (up-scan st %) (d/session-members-up st %))
                               [(constantly true) (constantly false)])))]
    (prop/for-all [moves (gen/vector gen-session-move 0 40)]
      (loop [st session-opened, now 1000, i 0, [[move by] & more :as left] moves]
        (if (empty? left)
          true
          (let [now     (+ now by)
                command (session-command st i move now)
                events  (when command (second (d/step st command)))
                states  (rest (reductions evolve st events))]
            (when (seq events)
              (swap! met #(merge-with + % (zipmap (session-met st command) (repeat 1)))))
            (if (every? agrees? states)
              (recur (or (last states) st) now (inc i) more)
              false)))))))

(deftest what-serves-is-what-a-scan-of-the-jobs-finds-after-every-event
  (let [met (atom {})
        r   (tc/quick-check 300 (serving-as-scanned d/evolve met) :seed 20261224)]
    (is (:pass? r) (pr-str (:smallest (:shrunk r))))
    (is (every? #(pos? (get @met % 0)) [:down-in-the-same-ms :down-after-the-clock-stepped-back])
        (str "the draws met both odd turns of the clock: " (pr-str @met))))
  (testing "the property sees a Job's end that leaves it serving"
    (let [ends-nothing (fn [st e] (cond-> (d/evolve st e)
                                    (= :job-ended (:event e)) (assoc :serving (:serving st))))]
      (is (not (:pass? (tc/quick-check 300 (serving-as-scanned ends-nothing (atom {})) :seed 20261224)))))))

(def ^:private registry-now {:qa :browser :landing :push-main})

(deftest a-workstream-is-bound-to-its-recipe-as-it-opens-and-at-each-activation
  (let [[s events] (run [{:command :create-workstream :identity id* :binding registry-now}])]
    (is (= {:qa :browser :landing :push-main :by :opened} (:binding s)) "bound as it opens")
    (is (= [:workstream-created :recipe-bound] (map :event events)) "in the commit that opens it")
    (testing "an activation binds it again, to what the registry declares then"
      (let [[s2 _ r] (d/step s {:command :append-entry :after 0 :row (row* :activated) :content "{}"
                                :binding {:qa nil :landing :pr-auto}})]
        (is (nil? r))
        (is (= {:qa nil :landing :pr-auto :by :activated} (:binding s2)))))
    (testing "an entry of another kind binds nothing, whatever it carries"
      (let [[s2] (d/step s {:command :append-entry :after 0 :row (row* :note) :content "n"
                            :binding {:qa nil :landing :pr-auto}})]
        (is (= (:binding s) (:binding s2)))))
    (testing "a binding that names no :qa or :landing is refused with the command"
      (is (= :binding-needs-qa-and-landing
             (refusal d/empty-state {:command :create-workstream :identity id* :binding {:qa :browser}})))
      (is (= :binding-needs-qa-and-landing
             (refusal s {:command :append-entry :after 0 :row (row* :activated) :content "{}" :binding :x}))))
    (is (= s (d/fold events)))))

(deftest a-workstream-opened-before-bindings-is-backfilled-once
  (let [[s] (run [{:command :create-workstream :identity id*}])]
    (is (nil? (:binding s)) "a command carrying none binds nothing, as one from before bindings")
    (let [[s2 events r] (d/step s {:command :bind-recipe :binding registry-now})]
      (is (nil? r))
      (is (= {:qa :browser :landing :push-main :by :backfill} (:binding s2)) "recorded as a backfill")
      (is (= [:recipe-bound] (map :event events)))
      (is (= :already-bound (refusal s2 {:command :bind-recipe :binding {:qa nil :landing :pr-auto}}))
          "one already bound keeps its binding"))
    (is (= :no-such-workstream (refusal d/empty-state {:command :bind-recipe :binding registry-now})))))

(deftest the-core-records-the-release-it-runs-on-its-own-stream
  (let [cmd (fn [release stream] {:command :record-running-release :release release :stream stream})
        [s events r] (d/step d/empty-state (cmd "20261215-120000-abc" d/release-stream))]
    (is (nil? r))
    (is (= "20261215-120000-abc" (:running-release s)))
    (is (= s (d/fold events)))
    (is (= :release-unchanged (refusal s (cmd "20261215-120000-abc" d/release-stream)))
        "a start on the release already recorded records nothing")
    (is (= "20261216-090000-def" (:running-release (first (d/step s (cmd "20261216-090000-def" d/release-stream))))))
    (is (= :not-the-release-stream (refusal d/empty-state (cmd "r" "nido/ws-1"))) "no other stream takes it")
    (is (= :not-a-workstream (refusal s {:command :create-workstream :identity id*}))
        "and the release stream takes nothing else")
    (is (= :release-needs-a-name (refusal d/empty-state (cmd "" d/release-stream))))))

(deftest a-projects-triggers-are-recorded-when-its-set-changed
  (let [t   (fn [n] {:name n :enabled? true})
        cmd (fn [triggers stream] {:command :record-triggers :triggers triggers :stream stream})
        k   d/triggers-stream
        [s events r] (d/step d/empty-state (cmd {"nido" [(assoc (t "nightly") :schedule {:at "00:00"})] "brian" []} k))]
    (is (nil? r))
    (is (= {"nido" [{:name "nightly" :enabled? true :schedule {:at "00:00"}}] "brian" []} (:project-triggers s))
        "a project with none is recorded as having none")
    (is (= s (d/fold events)))
    (is (= :triggers-unchanged (refusal s (cmd (:project-triggers s) k))))
    (let [[s2 events2] (d/step s (cmd (assoc (:project-triggers s) "brian" [(t "triage")]) k))]
      (is (= ["brian"] (map :project events2)) "one fact for the one that changed")
      (is (= (assoc (:project-triggers s) "brian" [(t "triage")]) (:project-triggers s2))))
    (is (= :not-the-triggers-stream (refusal d/empty-state (cmd {"nido" []} "nido/ws-1"))))
    (is (= :not-a-workstream (refusal s {:command :create-workstream :identity id*}))
        "and the triggers stream takes nothing else")
    (doseq [bad [nil {"" []} {"nido" nil} {"nido" [{:name "x"}]} {"nido" [{:name "" :enabled? true}]}]]
      (is (= :triggers-need-a-project-and-names (refusal d/empty-state (cmd bad k))) (pr-str bad)))))

(deftest a-unit-records-the-session-its-up-ran-under
  (let [[opened] (run [{:command :create-workstream :identity id*}
                       {:command :open-unit :unit "u" :project "nido" :goal "g"}])
        outcome (fn [s m] (d/step s (merge {:command :record-provision-outcome :unit "u" :attempt "p" :want :up} m)))]
    (testing "a failed :up names the session its start failed under"
      (let [[s events r] (outcome opened {:outcome :failed :detail "boom" :session-name "feat"})]
        (is (nil? r))
        (is (= "feat" (get-in s [:units "u" :session :name])))
        (is (= [:session-named :provision-recorded] (take 2 (map :event events))))
        (testing "and one under the same name again records no second name"
          (let [[_ events2] (outcome s {:outcome :done :cwd "/w/feat" :session-name "feat"})]
            (is (not-any? #(= :session-named (:event %)) events2))))))
    (testing "only an :up names one"
      (is (= :session-name-only-from-an-up
             (refusal opened {:command :record-provision-outcome :unit "u" :attempt "p" :want :stopped
                              :outcome :done :session-name "feat"}))))))

(deftest an-expired-asked-job-takes-its-ask-with-it
  ;; [buffer-answers-first] a clock that runs out on an asked Job disposes of its pending call:
  ;; the operator ask binding it is withdrawn, so no ask outlives its call
  (let [[s] (run [{:command :open-unit :unit "u" :project "p" :goal "g" :session-cwd "/w"}
                  {:command :start-job :job "t" :unit "u" :spec spec :now 1000}
                  {:command :admit-job :job "t" :now 1000}
                  {:command :record-outcome :job "t" :outcome :asked :now 1500 :call (merge {:id "c"} ready)}
                  {:command :raise-operator-ask :ask "a1" :binds ["t"] :concerns "u" :content ready :now 1600}])
        s2 (d/evolve s {:event :job-expired :job "t" :clock :schedule-to-start :at 9000})]
    (is (= :cancelled (get-in s2 [:jobs "t" :status])))
    (is (nil? (get-in s2 [:jobs "t" :call])))
    (is (= :withdrawn (get-in s2 [:operator-asks "a1" :status])))
    (is (empty? (d/violations s2)) "a state the store commits")))

(deftest a-conductors-job-has-no-clock-to-run-out
  ;; a conductor's Job opens with no clock whatever its workstream's units are limited to, so no
  ;; budget ends it and `:job-expired` need not say what a conductor that expired leaves behind
  (let [[s] (run [{:command :open-unit :unit "u" :project "p" :goal "g" :session-cwd "/w"
                   :limits {:budget-ms 1000}}
                  {:command :start-job :job "t" :unit "u" :spec spec :now 1000}
                  {:command :start-job :job "k" :unit nil :spec spec :now 1000}
                  {:command :admit-job :job "t" :now 1000}
                  {:command :admit-job :job "k" :now 1000}])]
    (is (= {:budget 1000} (get-in s [:jobs "t" :machine :timeouts])) "its unit's Job has one")
    (is (= {} (get-in s [:jobs "k" :machine :timeouts])))
    (is (nil? (refusal s {:command :expire-job :job "t" :clock :budget :now 9000000})))
    (doseq [clock [:budget :schedule-to-start]]
      (is (= :clock-not-run-out
             (refusal s {:command :expire-job :job "k" :clock clock :now 9000000}))))))

(deftest an-expired-conductor-job-puts-back-what-it-heard
  ;; [conductor-hears-every-outcome] a clock that runs out cancels the conductor's turn, so the
  ;; next one hears its items again
  (let [[s0] (run [{:command :create-workstream :identity id*}
                   {:command :open-unit :unit "u" :project "p" :goal "g" :session-cwd "/w"}
                   {:command :start-job :job "t" :unit "u" :spec spec :now 1000}
                   {:command :admit-job :job "t" :now 1000}
                   {:command :record-outcome :job "t" :outcome :failed :now 1500}])
        inbox (:inbox s0)
        heard (-> (d/evolve s0 {:event :job-started :job "k1" :unit nil :spec spec :hears (vec (keys inbox))
                                :at 2000 :requests [] :timeouts {:budget 1000}})
                  (steps [{:command :admit-job :job "k1" :now 2000}]))
        s (steps heard [{:command :expire-job :job "k1" :clock :budget :now 3000}])]
    (is (some #(and (= :job-ended (:kind %)) (= "t" (:job %))) (vals inbox)))
    (is (empty? (:inbox heard)))
    (is (= :cancelled (get-in s [:jobs "k1" :status])))
    (is (= inbox (:inbox s)) "every item is unheard again")
    (is (= 0 (:conductor-failures s 0)) "a cancelled turn counts toward no stop")
    (is (empty? (d/violations s)))
    (is (nil? (refusal s {:command :start-job :job "k2" :unit nil :spec spec :hears (vec (keys inbox)) :now 3001})))))

(deftest a-unit-with-an-unknown-admits-no-job
  ;; [effects-recorded-before-attempted-conductor-settles] a Job started before an unknown was
  ;; recorded on its unit is not admitted until the unknown is settled
  (let [[s] (run [{:command :open-unit :unit "u" :project "p" :goal "g" :session-cwd "/w"}
                  {:command :start-job :job "t" :unit "u" :spec spec :now 1000}
                  {:command :record-unknown :unit "u" :key "lost"}])]
    (is (= :unit-has-unknowns (refusal s {:command :admit-job :job "t" :now 1100})))
    (let [s2 (steps s [{:command :settle-unknown :unit "u" :key "lost" :how :observed}])]
      (is (nil? (refusal s2 {:command :admit-job :job "t" :now 1200}))))))

(deftest a-unit-with-an-unknown-records-no-attempt-of-a-job-admitted-before-it
  ;; [effects-recorded-before-attempted-conductor-settles] a Job admitted before an unknown was
  ;; recorded on its unit starts no Attempt until the unknown is settled
  (let [rec {:command :record-attempt :job "t" :attempt 1 :enclosure "e" :now 1200 :bound {:launcher {:pid 1}}}
        [s] (run [{:command :open-unit :unit "u" :project "p" :goal "g" :session-cwd "/w"}
                  {:command :start-job :job "t" :unit "u" :spec spec :now 1000}
                  {:command :admit-job :job "t" :now 1100}
                  {:command :record-unknown :unit "u" :key "lost"}])]
    (is (= :unit-has-unknowns (refusal s rec)))
    (let [s2 (steps s [{:command :settle-unknown :unit "u" :key "lost" :how :observed}])]
      (is (nil? (refusal s2 rec))))))

(deftest a-holdable-unit-runs-no-command-job
  ;; [workstream-command-job-is-a-landing-step] a command Job, the one kind whose report a cancellation
  ;; keeps, runs only in a UnitOfWork, which admits no hold: a workstream's unit refuses one that
  ;; is no step of its queued landing
  (let [[s] (run [{:command :open-unit :unit "u" :project "p" :goal "g" :session-cwd "/w"}])]
    (is (= :command-job-needs-a-unit-of-work
           (refusal s {:command :start-job :job "t" :unit "u" :spec command-spec :now 1000})))))

(deftest one-active-job-per-unit-excepts-only-a-job-waiting-beside-a-rebase
  (let [core-rb {:id "rb" :unit "u" :status :running :machine {:state :running :admissions [1]}
                 :spec {:executor :command :job-type :core-rebase :rebase-onto "c1"}}
        waiting (fn [id] {:id id :unit "u" :status :running :machine {:state :pending :admissions []} :spec spec})
        running (fn [id] {:id id :unit "u" :status :running :machine {:state :running :admissions [1]} :spec spec})
        two?    (fn [& ts] (boolean (some #(= :unit-has-two-active-jobs (:violation %))
                                          (d/violations {:units {"u" {:id "u" :first-job {:spec spec}}}
                                                         :jobs (into {} (map (juxt :id identity)) ts)}))))]
    (is (not (two? core-rb (waiting "t"))) "a job never admitted waits beside the core's rebase")
    (is (two? core-rb (running "t")) "a job admitted beside the core's rebase is a second")
    (is (two? (waiting "u first") (running "t")) "beside no rebase the waiting first job counts")
    (is (two? core-rb (waiting "t") (waiting "t2")) "one waits beside it, not two")
    (let [agent-rb #(assoc-in % [:spec :rebase-onto] "c1")]
      (is (not (two? core-rb (agent-rb (waiting "r")) (waiting "u first")))
          "save the agent's rebase and the unit's first job, neither admitted")
      (is (two? core-rb (agent-rb (running "r")) (waiting "u first")) "the agent's rebase admitted is a second")
      (is (two? core-rb (agent-rb (waiting "r")) (waiting "t")) "any job but the first is one too many")
      (is (two? core-rb (agent-rb (waiting "r")) (waiting "u first") (waiting "t"))))))

(deftest a-core-gives-times-that-order-every-sessions-commands
  (let [run (fn [asks] (rest (reductions (fn [t [session? wall]] (d/next-times t session? wall)) {:any 0 :session 0} asks)))]
    (is (= [10 11 11 11 12 20] (map :any (run [[true 10] [true 10] [false 10] [false 5] [true 11] [false 20]]))))
    (is (= [10 20 20 20 21] (map :any (run [[true 10] [false 20] [true 20] [false 20] [true 3]])))
        "a Session's may share the time of a command on another stream, never that of a Session's"))
  (is (d/session-command? d/empty-state {:command :open-session}))
  (is (d/session-command? {:session-stream {:id "s"}} {:command :commit-session-down}))
  (is (not (d/session-command? d/empty-state {:command :open-unit}))))

(deftest decide-itself-refuses-a-hold-on-a-unit-of-work
  (let [[s] (run [a-run])]
    (is (= :not-a-unit-of-work-command
           (get-in (d/decide s {:command :hold-unit :unit "review-queue-ab12"}) [:refused :reason])))))

(deftest a-workstream-opens-no-command-executor-job
  (let [[s]  (run [{:command :create-workstream :identity id*}])
        open (fn [spec] (d/decide s
                                  {:command :open-job :job "j" :type :command :owner {:kind :workstream :id "ws"}
                                   :budget-ms 1000 :now 1 :spec spec}))]
    (is (= :command-job-needs-a-unit-of-work
           (get-in (open command-spec) [:refused :reason])))
    (is (:events (open {:argv ["bb" "x"]})) "a process a client opens and runs itself is no such Job")))
