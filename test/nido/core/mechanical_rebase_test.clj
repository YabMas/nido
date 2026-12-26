(ns nido.core.mechanical-rebase-test
  "The core's own rebase of a unit onto a moved main: when it is due, what it waits for and what waits
   for it, and what each way it ends leaves — on the ledger, on the unit and in the conductor's
   inbox (canvas.claims.mechanical-rebase)."
  (:require [clojure.edn :as edn]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [nido.core.buffer :as b]
            [nido.core.domain :as d]
            [nido.core.policy :as policy]
            [nido.core.rebase :as rebase]
            [nido.test.sessions :as sessions]))

(def ^:private minute 60000)
(def ^:private agent-spec {:executor :claude :instructions "do the thing"})
(def ^:private call {:id "c" :question "Go?" :explored "x" :options [{:option "A" :consequence "x"}]})

(defn- step! [state c]
  (let [[s _ r] (d/step state c)]
    (is (nil? r) (pr-str (:command c) r))
    (is (empty? (d/violations s)) (pr-str c))
    s))

(defn- steps [state & commands] (reduce step! state (sessions/expand commands)))
(defn- refusal [state c] (:reason (nth (d/step state c) 2)))

(defn- note [commit at & holding]
  {:command :note-main-moved :project "p" :commit commit :observed-at at :holding (vec holding)})

(defn- ws
  "A workstream with unit u on commit c0, its session up at /w, its conductor having heard it come up."
  []
  (sessions/settle d/empty-state
                   [{:command :create-workstream :identity {:project :nido :external-refs [] :created-at "2026-12-20T00:00:00Z"}}
                    (note "c0" 1)
                    {:command :open-unit :unit "u" :project "p" :goal "g" :session-cwd "/w"}]))

(defn- moved [] (steps (ws) (note "c1" 10)))

(defn- argv [ws unit onto] ["bb" "step" ws unit onto])
(defn- rebases [state now & [pos]] (b/rebases {:rebase-argv argv :now now} {"nido/ws" {:state state :pos (or pos 1)}}))

(defn- started
  "`state` with the rebase the rules open at `now` started: [state job-id]."
  [state now & [pos]]
  (let [[c & more] (rebases state now pos)]
    (is (some? c) "a rebase is opened")
    (is (empty? more) "and only one")
    [(step! state (assoc (:command c) :now now)) (get-in c [:command :job])]))

(defn- ended [state job now output & [outcome]]
  (step! state (cond-> {:command :record-outcome :job job :attempt 1 :now now :outcome (or outcome :completed)}
                 output (assoc :output output))))

(defn- tried [state now output & [pos]]
  (let [[s job] (started state now pos)] (ended s job (inc now) output)))

(defn- turn-started [state job now]
  (steps state {:command :start-job :job job :unit "u" :spec agent-spec :now now}))
(defn- turn-admitted [state job now] (steps state {:command :admit-job :job job :now now}))
(defn- process-started
  "`state` with the record of `job`'s first Attempt committed, so a process of it may live."
  [state job now]
  (steps state {:command :record-attempt :job job :attempt 1 :enclosure (str "e-" job) :bound {:session "s"} :now now}))
(defn- turning "Main moved while turn t runs." []
  (-> (ws) (turn-started "t" 5) (turn-admitted "t" 6) (steps (note "c1" 10))))
(defn- items [state] (map #(dissoc % :id) (vals (:inbox state))))
(defn- handed [state] (filter #(= :rebase-handed-over (:kind %)) (items state)))
(defn- due? [state now] (boolean (seq (d/core-rebases-due state now))))
(defn- failing [commit] {:outcome :failed :onto commit :words "the fetch failed"})

(deftest a-note-gives-its-commit-to-every-unit-it-names
  ;; [main-move-note-takes-named-bases]: it names only units the stream has, and each is on it
  (let [s (steps (ws) (note "c1" 10 "u" "nobody"))]
    (is (= "c1" (get-in s [:units "u" :base])))
    (is (nil? (get-in s [:units "nobody"])) "a unit the stream has not is not made up")
    (is (empty? (d/rebases-owed s))))
  (let [s (steps (ws) {:command :open-unit :unit "q-unit" :project "q" :goal "g" :session-cwd "/q"}
                 (note "c1" 10 "q-unit"))]
    (is (= "c1" (get-in s [:units "q-unit" :base])) "a named unit of another project is on it too")))

(deftest a-clean-rebase-is-the-cores-and-wakes-nobody
  (let [s (moved)]
    (is (= [{:unit "u" :project "p" :onto "c1" :by :core}] (d/rebases-owed s)))
    (is (empty? (items s)) "noting main's move wakes nobody")
    (let [[c] (rebases s 100)]
      (is (= {:command :start-job :job "u rebase 1" :unit "u"
              :spec {:executor :command :job-type :core-rebase :argv ["bb" "step" "nido/ws" "u" "c1"] :rebase-onto "c1"
                     :cwd "/w"}}
             (:command c)))
      (let [[s job] (started s 100)]
        (testing "it runs in the commit that opened it, in the unit's session, requesting nothing"
          (is (= :running (get-in s [:jobs job :machine :state])))
          (is (= "/w" (get-in s [:jobs job :spec :cwd])))
          (is (= [] (get-in s [:jobs job :machine :requests])))
          (is (= {:kind :working :job job :unit "u" :rebase? true} (d/activity s))
              "the core works on the unit, and no agent does [stall-needs-you-as-error]"))
        (let [[s2 events] (d/step s {:command :record-outcome :job job :attempt 1 :now 1000 :outcome :completed
                                     :output {:outcome :rebased :onto "c1" :from "c0"}})]
          (is (= ["c1" nil] ((juxt :base :rebase) (get-in s2 [:units "u"]))))
          (is (empty? (items s2)) "nobody is woken")
          (is (empty? (d/rebases-owed s2)))
          (is (= [{:format :rebased :unit "u" :onto "c1" :by :core :checked? false :from "c0"}]
                 (keep #(when (= :entry-appended (:event %)) (edn/read-string (:content %))) events))
              "one entry says the core made it and nothing was checked")
          (is (= [:rebased] (map :kind (:ledger s2)))))))))

(deftest nothing-is-rebased-under-anybody
  (let [s (moved)]
    (testing "a running turn"
      (let [s (turning)]
        (is (not (due? s 100)))
        (is (empty? (rebases s 100)))
        (testing "a turn awaiting an answer, and one answered and not yet resumed"
          (let [s (steps s {:command :record-outcome :job "t" :outcome :asked :call call :now 30})]
            (is (not (due? s 100)))
            (let [s (steps s {:command :answer-call :job "t" :answer "yes"})]
              (is (not (due? s 100)))
              (is (nil? (refusal (steps s {:command :resume-job :job "t" :now 40}) {:command :admit-job :job "t" :now 41}))
                  "and the resumed turn is admitted, not kept waiting for a rebase that waits for it"))))
        (is (due? (steps s {:command :record-outcome :job "t" :outcome :completed :now 30}) 100) "its end frees it")))
    (testing "a hold, an unknown, a session that is not up"
      (is (not (due? (steps s {:command :hold-unit :unit "u"}) 100)))
      (is (not (due? (steps s {:command :record-unknown :unit "u" :key "k"}) 100)))
      (is (not (due? (steps s {:command :record-session-lost :unit "u"}) 100))))
    (testing "an open question to the person about it"
      (let [s (steps s {:command :start-job :job "k" :unit nil :hears [] :spec agent-spec}
                     {:command :record-outcome :job "k" :outcome :asked :call call}
                     {:command :raise-operator-ask :ask "a" :binds ["k"] :concerns "u"
                      :content (dissoc call :id)})]
        (is (not (due? s 100)))
        (is (due? (steps s {:command :answer-operator-ask :ask "a" :answer "yes" :by :person}) 100))))
    (testing "a change the landing queue is moving is not owed one at all"
      (doseq [step [:waiting :preparing :ready :landing :pushing]]
        (is (empty? (d/rebases-owed (assoc s :queued-landing {:unit "u" :step step}))) (name step)))
      (is (seq (d/rebases-owed (assoc s :queued-landing {:unit "u" :step :needs-work})))))
    (testing "the writer judges it again in the state it commits on"
      (let [c (assoc (:command (first (rebases s 100))) :now 100)]
        (is (= :no-rebase-due (refusal (steps s {:command :hold-unit :unit "u"}) c)))
        (is (= :not-the-noted-main (refusal (steps s (note "c2" 20)) c)) "and only onto the newest main")
        (is (= :rebase-needs-a-clock (refusal s (dissoc c :now))))))))

(deftest a-turn-waits-for-the-rebase-and-is-told-its-base-moved
  (let [waiting (turn-started (moved) "t" 20)]
    (is (= :unit-is-rebasing (refusal waiting {:command :admit-job :job "t" :now 21})) "due: the rebase goes first")
    (testing "the dispatcher takes no lease for it and leaves it waiting"
      (let [asked (atom 0)]
        (is (empty? (remove nil? (#'b/dispatch {"nido/ws" {:state waiting :pos 1}} 21 (fn [& _] (swap! asked inc) true)))))
        (is (zero? @asked))))
    (let [[s job] (started waiting 22)]
      (is (= :unit-is-rebasing (refusal s {:command :admit-job :job "t" :now 23})) "and while it runs")
      (let [s (-> (ended s job 24 {:outcome :rebased :onto "c1" :from "c0"}) (turn-admitted "t" 25))
            told (get-in s [:jobs "t" :spec :instructions])]
        (is (str/includes? told "its base was c0 and is now c1"))
        (is (str/ends-with? told "do the thing"))
        (testing "once: the unit's next turn is told nothing"
          (let [s (-> (steps s {:command :record-outcome :job "t" :outcome :completed :now 30})
                      (turn-started "t2" 31) (turn-admitted "t2" 32))]
            (is (= "do the thing" (get-in s [:jobs "t2" :spec :instructions])))))))
    (testing "several moves between two turns are told as one, from the base the last turn knew"
      (let [s (-> (moved) (tried 100 {:outcome :rebased :onto "c1" :from "c0"} 1)
                  (steps (note "c2" 200)) (tried 300 {:outcome :rebased :onto "c2" :from "c1"} 2)
                  (turn-started "t" 400) (turn-admitted "t" 401))]
        (is (str/includes? (get-in s [:jobs "t" :spec :instructions]) "its base was c0 and is now c2"))))
    (testing "a :rebased naming no base it moved from, of a unit whose base nido does not know, is settled [reported-outcome-is-settled]"
      ;; the copy was on that main already — a try whose outcome was lost, say: nothing moved to tell
      (let [s (tried (update-in (moved) [:units "u"] dissoc :base) 100 {:outcome :rebased :onto "c1"})]
        (is (= "c1" (get-in s [:units "u" :base])))
        (is (nil? (get-in s [:units "u" :moved])))
        (is (nil? (get-in s [:units "u" :rebase])))
        (is (empty? (d/rebases-owed s)) "the rebase is owed no more")))
    (testing "of a unit whose base nido knows, it is the move from that base"
      (let [s (tried (moved) 100 {:outcome :rebased :onto "c1"})]
        (is (= {:from "c0"} (get-in s [:units "u" :moved])))))))

(deftest a-queued-unit-starts-no-turn-on-an-older-main
  ;; [queued-units-turn-waits-while-behind]
  (let [queued  (fn [s step] (assoc s :queued-landing {:unit "u" :step step}))
        admit   {:command :admit-job :job "t" :now 21}
        waiting (turn-started (moved) "t" 20)]
    (testing "a new turn waits at every step the queue moves the change through, though no rebase is owed"
      (doseq [step [:waiting :preparing :ready :landing :pushing]
              :let [s (queued waiting step)]]
        (is (empty? (d/rebases-owed s)) (name step))
        (is (= :queued-unit-is-behind-main (refusal s admit)) (name step))
        (is (empty? (remove nil? (#'b/dispatch {"nido/ws" {:state s :pos 1}} 21 (constantly true)))) (name step))))
    (testing "it waits too where a rebase onto that main failed, or the unit has no base"
      (is (= :queued-unit-is-behind-main
             (refusal (assoc-in (queued waiting :ready) [:units "u" :rebase-failed] "c1") admit)))
      (is (= :queued-unit-is-behind-main
             (refusal (update-in (queued waiting :ready) [:units "u"] dissoc :base) admit))))
    (testing "it is admitted once the unit is on the newest main, still queued"
      (is (nil? (refusal (steps (queued waiting :ready) (note "c2" 30 "u")) admit)))
      (is (nil? (refusal (queued (turn-started (ws) "t" 5) :ready) admit)) "or was never off it"))
    (testing "another unit's change in the queue holds nothing"
      (is (nil? (refusal (assoc (steps (turn-started (moved) "t" 20) (note "c2" 30 "u"))
                                :queued-landing {:unit "other" :step :ready})
                         admit))))
    (testing "handed back by the queue it owes the core its rebase, which goes before the turn"
      (doseq [s [(queued waiting :needs-work) (dissoc (queued waiting :ready) :queued-landing)]]
        (is (= :unit-is-rebasing (refusal s admit)))
        (let [s (tried s 22 {:outcome :rebased :onto "c1" :from "c0"})]
          (is (nil? (refusal s (assoc admit :now 24)))))))))

(deftest a-turn-already-admitted-resumes-though-its-queued-unit-is-behind
  ;; [queued-units-turn-waits-while-behind]: it holds back only a turn never admitted before
  (let [s (-> (turning)
              (steps {:command :record-outcome :job "t" :outcome :asked :call call :now 30})
              (assoc :queued-landing {:unit "u" :step :ready})
              (steps {:command :answer-call :job "t" :answer "yes"}
                     {:command :resume-job :job "t" :now 40}))]
    (is (= "c0" (get-in s [:units "u" :base])) "behind the noted main")
    (is (nil? (refusal s {:command :admit-job :job "t" :now 41})))))

(deftest a-conflict-wakes-the-conductor-once-for-that-main
  (let [s (tried (moved) 100 {:outcome :conflicted :onto "c1" :paths ["a.clj" "b.clj"]})]
    (is (= [{:kind :rebase-handed-over :unit "u" :project "p" :onto "c1" :job "u rebase 1" :paths ["a.clj" "b.clj"]}]
           (items s)))
    (is (= [{:unit "u" :project "p" :onto "c1" :by :agent}] (d/rebases-owed s)))
    (is (empty? (rebases s (* 1000 minute) 2)) "the core does not try it again")
    (let [t (b/brief "nido/ws" s (vals (:inbox s)))]
      (is (re-find #"the rebase conflicts in a\.clj, b\.clj" t))
      (is (re-find #"unit u owes a rebase onto c1, p's new main\. It conflicts in a\.clj, b\.clj\. Start its next job as that rebase now" t)))
    (testing "a newer main starts over with the core, and the unheard item goes"
      (let [s (steps s (note "c2" 200))]
        (is (empty? (items s)))
        (is (= [:core] (map :by (d/rebases-owed s))))
        (is (due? s 201))))
    (testing "a conductor job that heard it and failed puts it back, unless main moved meanwhile"
      (let [heard (steps s {:command :start-job :job "k" :unit nil :hears (vec (keys (:inbox s))) :spec agent-spec})
            fail  {:command :record-outcome :job "k" :outcome :failed}]
        (is (= 1 (count (handed (steps heard fail)))))
        (is (empty? (handed (steps heard (note "c2" 200) fail))))))
    (testing "the agent's turn takes it over, and its record settles it"
      (let [s (steps s {:command :start-job :job "t" :unit "u" :rebase? true :spec agent-spec :now 200}
                     {:command :admit-job :job "t" :now 201}
                     {:command :record-rebase :unit "u" :onto "c1" :at "2026-12-20T01:00:00Z"})]
        (is (empty? (d/rebases-owed s)))
        (is (empty? (handed s)))))))

(deftest an-outcome-for-a-main-since-moved-past-wakes-nobody
  (let [[s job] (started (moved) 100)
        s (steps s (note "c2" 101))]
    (is (empty? (rebases s 102 2)) "one at a time")
    (let [s (ended s job 103 {:outcome :conflicted :onto "c1" :paths ["a"]})]
      (is (empty? (items s)))
      (is (= ["c2"] (map :onto (d/core-rebases-due s 104))) "and the newest main is due at once"))))

(deftest a-burst-of-moves-costs-one-rebase
  (let [s (steps (moved) (note "c2" 11) (note "c3" 12) (note "c4" 13))]
    (is (= ["c4"] (map (comp :rebase-onto :spec :command) (rebases s 100))))
    (is (empty? (items s)))
    (is (empty? (d/rebases-owed (tried s 100 {:outcome :rebased :onto "c4" :from "c0"}))))))

(deftest failures-wait-longer-each-time-and-are-handed-over-once
  (let [cap (policy/of [:rebase :max-failures])]
    (loop [s (moved) now 100 n 1 waits []]
      (let [s (tried s now (failing "c1") n)
            at (get-in s [:units "u" :rebase :retry-at])]
        (if (< n cap)
          (do (is (empty? (items s)) "below the cap nobody is woken")
              (is (not (due? s (dec at))))
              (is (due? s at))
              (is (= at (rebase/next-due {"ws" s} (inc now))))
              (recur s at (inc n) (conj waits (- at now 1))))
          (do (is (apply < (take 4 waits)) (str "each wait is longer " waits))
              (is (apply <= waits))
              (is (<= (apply max waits) (policy/of [:rebase :backoff :max-ms])))
              (is (= [{:kind :rebase-handed-over :unit "u" :project "p" :onto "c1" :job (str "u rebase " cap)
                       :words "the fetch failed"}]
                     (items s)))
              (is (empty? (rebases s (* 10000 minute) 99)))
              (is (re-find #"it kept failing — the fetch failed" (b/brief "nido/ws" s (vals (:inbox s)))))
              (testing "a newer main is tried at once, its failures counted anew"
                (let [s (tried (steps s (note "c2" 1000)) (* 10000 minute) (failing "c2") 100)]
                  (is (empty? (items s)))
                  (is (= 1 (get-in s [:units "u" :rebase :failures])))))))))))

(deftest a-conflict-never-put-back-is-handed-over-with-its-paths
  ;; [handed-over-names-the-conflict]: whatever the try that reaches the cap says
  (let [cap (policy/of [:rebase :max-failures])
        s   (reduce (fn [s n]
                      (tried s (* n 1000 minute)
                             (if (= 1 n) (assoc (failing "c1") :paths ["a.txt"]) (when (< n cap) (failing "c1"))) n))
                    (moved) (range 1 (inc cap)))
        [i :as heard] (handed s)]
    (is (= 1 (count heard)))
    (is (= ["a.txt"] (:paths i)))
    (is (some? (:words i)))
    (is (re-find #"conflicts in a.txt, and nido's tries kept failing" (b/brief "nido/ws" s (vals (:inbox s)))))
    (is (nil? (get-in (tried (steps s (note "c2" 1000)) (* 9000 minute) (failing "c2") 100) [:units "u" :rebase :paths]))
        "a newer main's tries name none of it")))

(deftest a-try-that-says-nothing-failed
  (let [settled (fn [f] (let [[s job] (started (moved) 100)] (get-in (f s job) [:units "u" :rebase])))]
    (testing "no report, a report of another main, a step that was killed"
      (doseq [[output outcome] [[nil :failed] [nil :completed] [{:outcome :rebased :onto "other"} :completed]
                                [{:outcome :who-knows :onto "c1"} :completed] [nil :cancelled]]]
        (is (= 1 (:failures (settled #(ended %1 %2 200 output outcome)))) (pr-str output outcome))))
    (testing "one that ran out of its budget, whose process then exits"
      (let [[s job] (started (moved) 100)
            late (+ 100 (policy/of [:rebase :budget-ms]) 1)
            s (steps (process-started s job 101) {:command :expire-job :job job :clock :budget :now late})]
        (is (= 1 (get-in s [:units "u" :rebase :failures])))
        (is (empty? (items s)))
        (is (not (due? s (* 1000 minute))) "nothing starts while its process lives")
        (is (due? (steps s {:command :record-outcome :job job :attempt 1 :outcome :cancelled :now (inc late)})
                  (* 1000 minute)))))))

(deftest an-occupied-session-is-looked-at-again-and-is-no-failure
  (let [busy {:outcome :occupied :onto "c1" :words "a shell is open in it"}
        wait (policy/of [:rebase :occupied-recheck-ms])
        s (loop [s (moved) now 100 n 1]
            (let [s (tried s now busy n)]
              (is (not (due? s (+ now wait))))
              (is (due? s (+ now 1 wait)))
              (if (< n 12) (recur s (+ now 1 wait) (inc n)) s)))]
    (is (zero? (get-in s [:units "u" :rebase :failures])))
    (is (empty? (items s)))
    (testing "meanwhile a turn of the unit starts"
      (is (nil? (refusal (turn-started s "t" 1) {:command :admit-job :job "t" :now 1}))))))

(deftest an-occupied-session-breaks-no-row-of-failures
  (let [cap  (policy/of [:rebase :max-failures])
        busy {:outcome :occupied :onto "c1" :words "a shell"}
        s    (loop [s (moved) now 100 n 1]
               (if (seq (d/core-rebases-due s now))
                 (let [s (-> s (tried now (failing "c1") n))]
                   (is (= n (get-in s [:units "u" :rebase :failures])))
                   (if (= n cap) s (recur (tried s (+ now (* 60 minute)) busy (+ 100 n)) (+ now (* 120 minute)) (inc n))))
                 s))]
    (is (= [:rebase-handed-over] (map :kind (items s))) "handed over all the same")
    (is (= "the fetch failed" (:words (first (items s)))))))

(deftest a-rebase-that-keeps-failing-is-told-though-main-keeps-moving
  ;; each newer main starts the count again, so the cap is never reached
  (let [[s now] (reduce (fn [[s now] n]
                          (let [c (str "c" n)
                                s (if (= 1 n) s (steps s (note c (dec now))))]
                            [(tried s now {:outcome :failed :onto c :words (str "could not be told " n)} n) (+ now (* 20 minute))]))
                        [(moved) 100] (range 1 6))]
    (is (= 1 (get-in s [:units "u" :rebase :failures])))
    (is (empty? (items s)))
    (is (= {:unit "u" :since 101 :words "could not be told 5"} (d/rebase-held-back s now)))))

(deftest a-rebase-somebody-holds-back-is-told-after-an-hour
  (let [busy (fn [onto words] {:outcome :occupied :onto onto :words words})
        told (policy/of [:rebase :held-told-ms])
        s    (tried (moved) 100 (busy "c1" "a shell"))]
    (is (nil? (d/rebase-held-back s (+ 100 told))) "not yet: the try ended a moment after 100")
    (is (= {:unit "u" :since 101 :words "a shell"} (d/rebase-held-back s (+ 101 told))))
    (testing "a newer main, and a try that failed, leave since when, with what the newest try said"
      (let [s (-> s (steps (note "c2" 1000)) (tried 2000 (busy "c2" "an editor") 2) (tried (* 60 minute) (failing "c2") 3))]
        (is (= {:unit "u" :since 101 :words "the fetch failed"} (d/rebase-held-back s (+ 101 told))))
        (testing "it is gone once the unit is brought on, or handed over"
          (is (nil? (d/rebase-held-back (tried s (* 200 minute) {:outcome :rebased :onto "c2" :from "c0"} 4) (* 900 minute))))
          (is (nil? (d/rebase-held-back (tried s (* 200 minute) {:outcome :conflicted :onto "c2" :paths ["a"]} 4) (* 900 minute)))))))
    (is (empty? (items s)) "and nobody is woken")))

(deftest a-hold-leaves-the-rebase-running-and-a-release-makes-it-due
  (let [[s job] (started (moved) 100)
        s (steps s {:command :hold-unit :unit "u" :now 101})]
    (is (= :running (get-in s [:jobs job :status])))
    (is (empty? (items s)) "and nobody is told a job was cancelled")
    (let [s (ended s job 102 (failing "c1"))
          s (steps s {:command :release-unit :unit "u"})]
      (is (due? s 103) "the wait after the failure is over")
      (is (= :unit-is-rebasing (refusal (turn-started s "t" 104) {:command :admit-job :job "t" :now 104}))
          "and the rebase goes before the unit's next turn")))
  (testing "released while the turn the hold cancelled is still being ended, the next turn waits for the rebase"
    (let [s (-> (turning)
                (process-started "t" 21)
                (steps {:command :hold-unit :unit "u" :now 22} {:command :release-unit :unit "u"})
                (turn-started "t2" 23))]
      (is (empty? (rebases s 24)))
      (is (= :unit-is-rebasing (refusal s {:command :admit-job :job "t2" :now 24})))
      (is (due? (steps s {:command :record-outcome :job "t" :attempt 1 :outcome :cancelled :now 25}) 26))))
  (testing "a turn cancelled before its Attempt was recorded has no process to wait for"
    (let [s (steps (turning) {:command :hold-unit :unit "u" :now 22} {:command :release-unit :unit "u"})]
      (is (due? s 24)))))

(deftest an-ask-about-the-unit-leaves-the-rebase-running
  (let [[s job] (started (steps (moved) {:command :start-job :job "k" :unit nil :hears [] :spec agent-spec}) 100)
        s (steps s {:command :record-outcome :job "k" :outcome :asked :call call}
                 {:command :raise-operator-ask :ask "a" :binds ["k"] :concerns nil :content (dissoc call :id)})]
    (is (= :running (get-in s [:jobs job :status])))))

(deftest the-first-turn-waits-for-the-rebase-whoever-makes-it
  (let [first-job {:spec agent-spec}
        opened (steps (ws) {:command :open-unit :unit "n" :project "p" :goal "g" :first-job first-job}
                      (note "c1" 10 "u")
                      {:command :record-provision-outcome :unit "n" :attempt "a" :want :up :outcome :done :cwd "/n"})
        start {:command :start-job :job "n first" :unit "n" :spec agent-spec :now 20}]
    (is (empty? (d/first-jobs-owed opened)))
    (is (= :unit-owes-a-rebase (refusal opened start)))
    (testing "the core's rebase is not its first job"
      (let [s (tried opened 20 {:outcome :rebased :onto "c1" :from "c0"})]
        (is (= ["n first"] (map :job (d/first-jobs-owed s))))))
    (testing "one opened before main moved on is not admitted, and bars no rebase, the agent's neither"
      (let [s (-> (tried opened 20 {:outcome :rebased :onto "c1" :from "c0"}) (steps start (note "c2" 30 "u")))]
        (is (= :unit-is-rebasing (refusal s {:command :admit-job :job "n first" :now 31})))
        (let [s (tried s 31 {:outcome :conflicted :onto "c2" :paths ["a"]} 2)]
          (is (= :unit-owes-a-rebase (refusal s {:command :admit-job :job "n first" :now 40})))
          (is (re-find #"Start its next job as that rebase now" (b/brief "nido/ws" s [])) "nobody waits for the job that waits")
          (let [s (steps s {:command :start-job :job "r" :unit "n" :rebase? true :spec agent-spec :now 41}
                         {:command :admit-job :job "r" :now 42}
                         {:command :record-rebase :unit "n" :onto "c2" :at "2026-12-20T01:00:00Z"})]
            (is (= :unit-has-active-job (refusal s {:command :admit-job :job "n first" :now 43})) "one at a time")
            (is (nil? (refusal (steps s {:command :record-outcome :job "r" :outcome :completed :now 44})
                               {:command :admit-job :job "n first" :now 45})))))))))

(deftest a-first-turn-whose-question-was-answered-goes-on-though-main-moved
  ;; [resumed-first-turn-waits-for-no-rebase]: unended, it bars the rebase, so waiting for that
  ;; rebase would hold both for good
  (let [s (-> (steps (ws) {:command :open-unit :unit "n" :project "p" :goal "g" :first-job {:spec agent-spec}}
                     (note "c1" 10 "u")
                     {:command :record-provision-outcome :unit "n" :attempt "a" :want :up :outcome :done :cwd "/n"})
              (tried 20 {:outcome :rebased :onto "c1" :from "c0"})
              (steps {:command :start-job :job "n first" :unit "n" :spec agent-spec :now 22}
                     {:command :admit-job :job "n first" :now 23})
              (process-started "n first" 24)
              (steps {:command :record-outcome :job "n first" :attempt 1 :outcome :asked :call call :now 25}
                     (note "c2" 30 "u")
                     {:command :answer-call :job "n first" :answer "A" :now 40}))]
    (is (not (due? s 41)) "the unended turn bars the rebase")
    (let [s (steps s {:command :resume-job :job "n first" :now 41})]
      (is (not (due? s 42)))
      (is (nil? (refusal s {:command :admit-job :job "n first" :now 42})) "so the turn does not wait for it")
      (let [s (steps s {:command :admit-job :job "n first" :now 42}
                     {:command :record-outcome :job "n first" :attempt 2 :outcome :completed :now 50})]
        (is (due? s 51) "and once it ended the rebase is due")))))

(deftest a-later-turn-whose-question-was-answered-goes-on-though-main-moved
  (let [s (steps (ws) {:command :start-job :job "t" :unit "u" :spec agent-spec :now 5}
                 {:command :admit-job :job "t" :now 6}
                 {:command :record-outcome :job "t" :attempt 1 :outcome :asked :call call :now 7}
                 (note "c1" 10))]
    (is (not (due? s 11)) "a turn that waits for its answer bars the rebase")
    (let [s (steps s {:command :answer-call :job "t" :answer "A" :now 12}
                   {:command :resume-job :job "t" :now 13})]
      (is (nil? (refusal s {:command :admit-job :job "t" :now 14})))
      (is (due? (steps s {:command :admit-job :job "t" :now 14}
                       {:command :record-outcome :job "t" :attempt 2 :outcome :completed :now 20})
                21) "the rebase comes once it ended"))))

(deftest settled-rebases-leave-the-state
  (let [busy {:outcome :occupied :onto "c1" :words "open"}
        s (loop [s (moved) now 100 n 1]
            (let [s (tried s now busy n)]
              (if (< n (+ 5 d/settled-client-jobs-held)) (recur s (+ now (* 60 minute)) (inc n)) s)))]
    (is (= d/settled-client-jobs-held (count (filter d/core-rebase? (vals (:jobs s))))))
    (is (not-any? #(get-in % [:spec :argv]) (vals (:jobs s))))))

(deftest the-rules-open-a-rebase-on-a-commit-and-when-a-wait-ends
  (let [sent (atom [])
        buffer (b/start {:submit #(swap! sent conj %) :spec-fn (constantly nil) :rebase-argv argv})
        opened (fn [] (distinct (keep #(when (= :core-rebase (get-in % [:command :spec :job-type])) (:key %)) @sent)))
        wait-for (fn [n] (loop [i 0] (if (or (= n (count (opened))) (> i 100)) (opened) (do (Thread/sleep 20) (recur (inc i))))))]
    (try
      (b/changed! buffer [{:ws "nido/ws" :pos 1 :state (moved)}])
      (is (= ["buffer/rebase/nido/ws/u rebase 1"] (wait-for 1)))
      ;; a wait that ends shortly, announced by no commit
      (let [s (tried (moved) 100 (failing "c1"))]
        (b/changed! buffer [{:ws "nido/ws" :pos 2 :state (assoc-in s [:units "u" :rebase :retry-at]
                                                                  (+ 200 (System/currentTimeMillis)))}])
        (is (= ["buffer/rebase/nido/ws/u rebase 1" "buffer/rebase/nido/ws/u rebase 2"] (wait-for 2))))
      (finally (b/stop! buffer)))))

(deftest a-rebase-given-back-is-admitted-again-only-while-due
  ;; [core-rebase-admitted-only-when-due]
  (let [[s job] (started (moved) 100)
        s       (step! s {:command :unadmit-job :job job :now 101})]
    (is (due? s 102) "the rebase given back is due in the state its re-admission commits on")
    (is (nil? (refusal s {:command :admit-job :job job :now 102})) "still due: admitted again")
    (is (empty? (rebases s 102 2)) "and no second rebase of the core's is opened beside it")
    (is (= :unit-is-rebasing
           (refusal s {:command :start-job :job "u rebase 2" :unit "u" :now 102
                       :spec {:executor d/command-executor :job-type d/core-rebase
                              :argv (argv "nido/ws" "u" "c1") :rebase-onto "c1" :cwd "/w"}})))
    (is (= :no-rebase-due (refusal (steps s {:command :hold-unit :unit "u"}) {:command :admit-job :job job :now 102}))
        "no longer due once held")
    (is (some? (refusal (steps s (note "c2" 20)) {:command :admit-job :job job :now 102}))
        "nor once a newer main is noted")))

(deftest a-rebase-given-back-onto-an-older-main-bars-nothing
  ;; [obsolete-waiting-rebase-bars-nothing]
  (let [[s job] (started (moved) 100)
        s       (steps s {:command :unadmit-job :job job :now 101} (note "c2" 102))]
    (is (= :cancelled (get-in s [:jobs job :status])) "the rebase onto the older main is ended")
    (is (= [{:unit "u" :project "p" :onto "c2" :by :core}] (d/core-rebases-due s 200)) "the rebase onto the newer one is due")
    (let [[s _] (started s 200 2)]
      (is (= 2 (count (filter d/core-rebase? (vals (:jobs s)))))))))

(deftest a-rebase-overtaken-before-it-is-given-back-bars-nothing
  ;; [obsolete-waiting-rebase-bars-nothing]: main moves while it is admitted, then its admission returns
  (let [[s job] (started (moved) 100)
        s       (steps s (note "c2" 101))]
    (is (= :running (get-in s [:jobs job :status])) "admitted, it is left to end by itself")
    (let [s (steps s {:command :unadmit-job :job job :now 102})]
      (is (= :cancelled (get-in s [:jobs job :status])))
      (is (= ["c2"] (map :onto (d/core-rebases-due s 200))))
      (is (empty? (items s)) "and nobody is told")
      (let [s (tried s 200 {:outcome :rebased :onto "c2" :from "c0"} 2)]
        (is (nil? (refusal (turn-started s "t" 300) {:command :admit-job :job "t" :now 301})))))))

(deftest a-newer-main-is-rebased-onto-beside-both-jobs-that-wait
  ;; [waiting-jobs-bar-no-newer-rebase]: the agent's rebase and the unit's first Job, neither admitted
  (let [admit  (fn [job now] {:command :admit-job :job job :now now})
        s (-> (steps (ws) {:command :open-unit :unit "n" :project "p" :goal "g" :first-job {:spec agent-spec}}
                     (note "c1" 10 "u")
                     {:command :record-provision-outcome :unit "n" :attempt "a" :want :up :outcome :done :cwd "/n"})
              (tried 20 {:outcome :rebased :onto "c1" :from "c0"})
              (steps {:command :start-job :job "n first" :unit "n" :spec agent-spec :now 30} (note "c2" 31 "u"))
              (tried 32 {:outcome :conflicted :onto "c2" :paths ["a"]} 2)
              (steps {:command :start-job :job "r" :unit "n" :rebase? true :spec agent-spec :now 41}
                     (note "c3" 42 "u")))]
    (is (= ["c3"] (map :onto (d/core-rebases-due s 50))))
    (let [[s job] (started s 50 3)]
      (doseq [waiting ["r" "n first"]]
        (is (= :unit-is-rebasing (refusal s (admit waiting 51))) waiting))
      (testing "once it is made, the two that waited run one at a time"
        (let [s (-> (ended s job 60 {:outcome :rebased :onto "c3" :from "c1"}))
              _ (is (= :unit-has-active-job (refusal s (admit "n first" 61))) "the agent's rebase goes first")
              s (steps s (admit "r" 61))]
          (is (= :unit-has-active-job (refusal s (admit "n first" 62))))
          (is (nil? (refusal (steps s {:command :record-outcome :job "r" :outcome :completed :now 63})
                             (admit "n first" 64))))))
      (testing "a conflict onto it is the waiting agent rebase's to resolve"
        (let [s (ended s job 60 {:outcome :conflicted :onto "c3" :paths ["a"]})]
          (is (= :unit-owes-a-rebase (refusal s (admit "n first" 61))))
          (is (nil? (refusal s (admit "r" 61)))))))))

;; A rebase given back whose rebase is settled some other way while it waits: no newer main ends it.
(deftest a-rebase-given-back-that-nobody-owes-any-more-bars-nothing
  (let [[s job] (started (moved) 100)
        s       (steps s {:command :unadmit-job :job job :now 101})
        status  #(get-in % [:jobs job :status])
        turn-in #(refusal (turn-started % "t" 103) {:command :admit-job :job "t" :now 104})]
    (testing "its unit is on that main already, by a note naming it, or by its agent's record"
      (doseq [c [(note "c1" 102 "u")
                 {:command :record-rebase :unit "u" :onto "c1" :at "2026-12-20T01:00:00Z"}
                 {:command :record-rebase-failed :unit "u" :onto "c1" :reason "x" :at "2026-12-20T01:00:00Z"}]
              :let [s (steps s c)]]
        (is (= :cancelled (status s)) (:command c))
        (is (nil? (turn-in s)) (:command c))
        (is (empty? (items s)) "and nobody is told")))
    (testing "its unit ended: its session is no longer kept up by it"
      (is (= [:stopped] (map :want (d/sessions-owed (steps s {:command :record-merge :unit "u"}))))))
    (testing "one still owed is kept: held, or noted again onto the same main"
      (is (= :running (status (steps s {:command :hold-unit :unit "u"}))))
      (is (= :running (status (steps s (note "c1" 102))))))))

(deftest the-core-s-rebase-is-never-opened-on-a-unit-of-work-s-command-path
  ;; [core-rebase-is-onto-the-newest-main] [core-rebase-runs-as-it-is-opened]
  (let [c (assoc (:command (first (rebases (moved) 100))) :now 100)]
    (is (= :no-rebase-due (refusal (assoc (ws) :unit-of-work {:id "r"}) c)) "judged by what is due, on every stream")
    (is (= :rebase-needs-a-clock (refusal (assoc (moved) :unit-of-work {:id "r"}) (dissoc c :now))))))

(deftest a-first-base-is-no-move
  ;; [moved-base-is-told-to-the-next-turn]: a turn is told a move only from a base nido knew
  (let [s (sessions/settle d/empty-state
                           [{:command :create-workstream :identity {:project :nido :external-refs [] :created-at "2026-12-20T00:00:00Z"}}
                            {:command :open-unit :unit "u" :project "p" :goal "g" :session-cwd "/w"}])
        s (steps s (note "c1" 10 "u"))]
    (is (= "c1" (get-in s [:units "u" :base])))
    (is (nil? (get-in s [:units "u" :moved])))
    (is (not (str/includes? (get-in (-> s (turn-started "t" 20) (turn-admitted "t" 21)) [:jobs "t" :spec :instructions])
                            "rebased")))))

(deftest a-told-move-says-that-earlier-results-stand
  ;; [moved-base-is-told-to-the-next-turn]: told only that nothing was checked, an agent runs
  ;; everything again on each move of main
  (let [s    (-> d/empty-state
                 (assoc-in [:units "u"] {:id "u" :base "c1" :moved {:from "c0"}})
                 (assoc-in [:jobs "t"] {:id "t" :unit "u" :spec {:instructions "go"}
                                        :machine {:admissions [] :attempts []}}))
        said (get-in (#'d/told-of-the-move s "t") [:jobs "t" :spec :instructions])]
    (is (str/includes? said "its base was c0 and is now c1"))
    (is (str/includes? said "still stands unless what main brought in between"))
    (is (str/ends-with? said "\n\ngo") "and then what it was asked")))

(deftest the-core-s-rebase-keeps-a-read-only-its-command-gave-outside-code-held
  ;; [code-held-admits-the-rebase]
  (let [spec-of (fn [state extra]
                  (let [c (update-in (:command (first (rebases state 100))) [:spec] merge extra)
                        s (step! state (assoc c :now 100))]
                    (get-in s [:jobs (:job c) :spec])))
        held    (reduce (fn [s kind] (step! s {:command :append-entry :after (d/latest-seq s)
                                               :row {:kind kind :at "t" :ext "edn"} :content "{}"}))
                        (moved) [:activated :design])]
    (is (nil? (d/code-held (moved))))
    (is (true? (:read-only? (spec-of (moved) {:read-only? true}))))
    (is (not (contains? (spec-of (moved) {}) :read-only?)) "one that gave none starts without one")
    (is (= :design-not-cleared (d/code-held held)))
    (is (not (contains? (spec-of held {:read-only? true}) :read-only?)) "the held rebase has it dropped")))

(deftest a-rebase-the-machine-can-never-run-says-so
  (let [cap     (policy/of [:rebase :max-failures])
        [s job] (started (reduce #(tried %1 (* %2 1000 minute) (failing "c1") %2) (moved) (range 1 cap)) (* cap 1000 minute) cap)
        why     "it asks 40.0G and this host has 23.5G"
        ;; the dispatcher expires only a Job that waits, and this one opens admitted; the event says why all the same
        s       (d/evolve s {:event :job-expired :job job :clock :never-fits :why why :at (inc (* cap 1000 minute))})]
    (is (str/includes? (pr-str (handed s)) why) (pr-str (items s)))
    (is (not (str/includes? (pr-str s) "ran out of time")))))
