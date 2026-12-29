(ns nido.core.dispatch-test
  "The dispatcher (nido.core.buffer) over the Job machine the domain keeps: Jobs open Pending, are
   admitted while their Requests fit the catalogue, Starved while they do not, and Aborted once a
   trigger's :budget of admitted time runs out."
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [nido.core.buffer :as b]
            [nido.core.domain :as d]
            [nido.boot.jobs]
            [nido.core.release]
            [nido.platform.admission]
            [nido.platform.enclosure.container]
            [nido.test.sessions :as sessions]
            [nido.ui.chat-change]))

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
                   {:command :record-provision-outcome :unit id :attempt (str "a-" id) :want :up :outcome :done :cwd "/w"}])]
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

(def ^:private agent-cpu {:resource "cpu" :amount 200})

(deftest every-job-requests-the-machine-s-memory-and-cpu-and-waits-for-its-lease
  (let [s (fire "a" 100 nil)
        t (first (vals (:jobs s)))]
    (is (= [d/memory-request agent-cpu] (get-in t [:machine :requests]))
        "a Job of no trigger's cap still asks for memory, and for its JobType's CPU")
    (is (= :pending (get-in t [:machine :state])))
    (is (not (d/attempt-awaited? t)) "and nothing starts before the dispatcher admits it")
    (testing "admitted once the machine's gate leases it"
      (let [held (atom [])
            ds (remove nil? (#'b/dispatch {"work:p/a" {:state s}} 200 (fn [k start] (swap! held conj [k start]) true)))]
        (is (= [{:command :admit-job :job (:id t)}] (mapv :command ds)))
        (is (= [{:kind :agent-run :type :agent :class :background :arrival 100 :cpu 200}] (map second @held))
            "one start of the memory Request's kind, carrying the CPU Request")))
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

(deftest a-job-the-host-can-never-cover-ends-saying-so
  (let [a      (fire "a" 100 {:budget-ms 1000})
        job    (key (first (:jobs a)))
        states {"work:p/a" {:state a} "work:p/b" {:state (fire "b" 110 {:budget-ms 1000})}}
        hold!  (fn [k _] (if (.contains ^String k "p/a") {:never-fits "a start of kind x can never start here"} true))
        ds     (remove nil? (#'b/dispatch states 200 hold!))
        s      (apply-all states 200 ds)
        t      (get-in s ["work:p/a" :state :jobs job])]
    (is (= [:expire-job :admit-job] (mapv (comp :command :command) ds)) "the one behind it is admitted in the same pass")
    (is (= :failed (get-in t [:machine :state])))
    (is (= {:reason :never-fits :why "a start of kind x can never start here"} (:detail t)))
    (testing "an admitted Job is not ended so"
      (let [r (step! a {:command :admit-job :job job :now 100})]
        (is (:refused (d/decide r {:command :expire-job :job job :clock :never-fits :why "w" :now 200})))))))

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
        "a trigger with no :max-in-flight holds no resource, and its :budget still bounds every job")
    (is (= {:exclusive ["recovery/jvm-oom"] :budget-ms 3600000}
           (:limits (fire-unit {:project :brian :payload {:id "x" :cause "jvm-oom"}
                                :trigger (-> trigger (dissoc :max-in-flight)
                                             (assoc :exclusive ["recovery/{{event/cause}}"]))}
                               "u" "g")))
        "its exclusives are rendered on the fire's event, one per cause")))

(defn- ws-fire
  "Workstream `ws`'s unit `u` of trigger t, opened at `now` under `limits`, its session up and its
   first job started — a fire that opened a workstream rather than a UnitOfWork."
  [u now limits]
  (let [s (reduce step! (assoc d/empty-state :identity {:project :p :created-at "2026-12-10T00:00:00Z"})
                  [{:command :open-unit :unit u :project "p" :goal "g" :trigger "t" :limits limits
                    :first-job {:spec spec} :now now}
                   {:command :record-provision-outcome :unit u :attempt (str "a-" u) :want :up :outcome :done :cwd "/w"}])]
    (step! s (merge {:command :start-job :now now} (first (d/first-jobs-owed s))))))

(deftest a-unit-holds-its-trigger-s-unit-until-it-ends-not-only-while-a-job-runs
  (let [a   (ws-fire "a" 100 in-flight-1)
        ja  (key (first (:jobs a)))
        a   (-> a (step! {:command :admit-job :job ja :now 100})
                (step! {:command :record-outcome :job ja :attempt 1 :outcome :completed :now 200}))
        states {"p/ws-a" {:state a} "work:p/b" {:state (fire "b" 150 in-flight-1)}}]
    (is (= :open (get-in a [:units "a" :status])) "its first Job ended, its unit is still open")
    (is (= [["work:p/b" :starve-job]]
           (mapv (juxt :ws (comp :command :command)) (remove nil? (#'b/dispatch states 300 (constantly true)))))
        "the open unit still holds the trigger's one unit: the next fire waits")))

(deftest a-job-s-lease-nests-only-in-the-lease-of-the-job-that-owns-it
  (let [ws  (assoc d/empty-state :identity {:project :p :created-at "2026-12-10T00:00:00Z"})
        own {:kind :workstream :id "p/ws-1"}
        s   (-> ws
                (step! {:command :open-job :job "p" :type :review :owner own :budget-ms 60000 :spec {} :now 100})
                (step! {:command :admit-job :job "p" :now 110})
                (step! {:command :open-job :job "c" :type :review-judge :owner {:kind :job :id "p"}
                        :budget-ms 60000 :spec {} :now 120})
                (step! {:command :open-job :job "x" :type :review-judge :owner own :budget-ms 60000 :spec {} :now 130}))
        held (atom {})
        hold! (fn [k start] (swap! held assoc k (:parent start)) true)]
    (#'b/dispatch {"p/ws-1" {:state s}} 200 hold!)
    (is (= {"p/ws-1/c/1" "p/ws-1/p/1" "p/ws-1/x/1" nil} @held)
        "a child nests in its owning Job's lease; an independent Job in none")))

(deftest a-job-is-asked-of-the-gate-in-the-class-its-committed-state-gives-it
  (let [ws  (assoc d/empty-state :identity {:project :p :created-at "2026-12-10T00:00:00Z"})
        own {:kind :workstream :id "p/ws-1"}
        s   (-> ws
                (step! {:command :open-job :job "p" :type :review :owner own :budget-ms 60000 :spec {} :now 100})
                (step! {:command :admit-job :job "p" :now 110})
                (step! {:command :open-job :job "c" :type :review-judge :owner {:kind :job :id "p"}
                        :budget-ms 60000 :spec {} :now 120}))
        f   (fire "b" 150 nil)
        fj  (key (first (:jobs f)))
        classes (atom {})
        hold! (fn [k start] (swap! classes assoc k (:class start)) true)]
    (#'b/dispatch {"p/ws-1" {:state s} "work:p/b" {:state f}} 200 hold!)
    (is (= {"p/ws-1/c/1" :unit (str "work:p/b/" fj "/1") :background} @classes)
        "a workstream's Job is :unit, a child its owner's, a trigger fire's :background")
    (testing "the class each kind of Job reads as"
      (is (= :person (d/admission-class ws {:id "k" :hears {"1" {:kind :chat}}}))
          "a conductor hearing a person's message")
      (is (= :unit (d/admission-class ws {:id "k" :hears {"1" {:kind :unit-ended}}}))
          "a workstream's conductor hearing no person")
      (is (= :person (d/admission-class (assoc d/empty-state :operator-stream {:id "op"})
                                        {:id "k" :owner {:kind :operator :id "op"}}))
          "a Job the operator owns: a person's verb run in no Job")
      (is (= :person (d/admission-class (assoc-in ws [:jobs "o"] {:id "o" :owner {:kind :operator :id "op"}})
                                        {:id "k" :owner {:kind :job :id "o"}}))
          "a child of a person's Job is the person's")
      (is (= :background (d/admission-class f (val (first (:jobs f))))) "a trigger fire's unit"))))

(deftest waiting-jobs-are-asked-of-the-gate-nested-first-then-by-class-then-by-arrival
  ;; [order-is-class-then-arrival]: with room for one start, the gate takes the Job first in its
  ;; order, never merely the oldest-opened.
  (let [ws  (assoc d/empty-state :identity {:project :p :created-at "2026-12-10T00:00:00Z"})
        own {:kind :workstream :id "p/ws-1"}
        f   (fire "b" 100 nil)
        fj  (key (first (:jobs f)))
        s   (step! ws {:command :open-job :job "u" :type :review :owner own :budget-ms 60000 :spec {} :now 150})
        asked (atom [])
        one!  (fn [k _] (swap! asked conj k) (= 1 (count @asked)))
        cmds  (fn [states] (into {} (map (juxt :ws (comp :command :command))) (remove nil? (#'b/dispatch states 200 one!))))]
    (is (= {"p/ws-1" :admit-job "work:p/b" :starve-job} (cmds {"p/ws-1" {:state s} "work:p/b" {:state f}}))
        "the younger :unit Job goes ahead of the older :background one")
    (is (= "p/ws-1/u/1" (first @asked)))
    (testing "a Job nested in a running Job's lease goes ahead of every Job that is not, whatever its class"
      (reset! asked [])
      (let [p (-> ws
                  (step! {:command :open-job :job "p" :type :review :owner own :budget-ms 60000 :spec {} :now 50})
                  (step! {:command :admit-job :job "p" :now 60})
                  (step! {:command :open-job :job "u" :type :review :owner own :budget-ms 60000 :spec {} :now 70})
                  (step! {:command :open-job :job "c" :type :review-judge :owner {:kind :job :id "p"}
                          :budget-ms 60000 :spec {} :now 160}))]
        (cmds {"p/ws-1" {:state p} "work:p/b" {:state f}})
        (is (= ["p/ws-1/c/1" "p/ws-1/u/1"] @asked)
            "the nested child first; the :unit Job refused, the :background one behind it is not asked")))))

(defn- await-until [pred]
  (let [until (+ (System/currentTimeMillis) 5000)]
    (loop [] (cond (pred) true (> (System/currentTimeMillis) until) false :else (do (Thread/sleep 10) (recur))))))

(deftest a-backlog-of-commits-is-one-pass-and-a-job-it-ended-is-never-asked-of-the-gate
  ;; The gate is slow and commits keep coming: the Job that ended while the gate was asked for
  ;; another is passed over in that same pass, and what piled up behind it is decided on at once.
  (let [own  {:kind :workstream :id "p/ws-1"}
        ws   (assoc d/empty-state :identity {:project :p :created-at "2026-12-10T00:00:00Z"})
        open (fn [s job now] (step! s {:command :open-job :job job :type :review :owner own :budget-ms 60000 :spec {} :now now}))
        t0   (System/currentTimeMillis)
        s1   (-> ws (open "a" t0) (open "b" (+ 1 t0)))
        s2   (step! s1 {:command :record-outcome :job "b" :outcome :cancelled :now (+ 2 t0)})
        asked (atom []), syncs (atom 0), submitted (atom [])
        in-a  (promise), go (promise)
        machine {:sync! (fn [_] (swap! syncs inc))
                 :hold! (fn [k _]
                          (swap! asked conj k)
                          (when (= "p/ws-1/a/1" k) (deliver in-a true) (deref go 5000 nil))
                          true)}
        buf (b/start {:submit #(swap! submitted conj %) :spec-fn (constantly nil) :machine machine})]
    (try
      (b/changed! buf [{:ws "p/ws-1" :pos 1 :state s1}])
      (is (deref in-a 5000 false) "the gate is being asked for a")
      (b/changed! buf [{:ws "p/ws-1" :pos 2 :state s2}])
      (dotimes [i 50] (b/changed! buf [{:ws (str "p/other-" i) :pos (+ 3 i) :state ws}]))
      (deliver go true)
      (is (await-until #(= 2 @syncs)))
      (Thread/sleep 100)
      (is (not-any? #{"p/ws-1/b/1"} @asked) "b ended while a was asked for: no lease is taken for it")
      (is (some #(= {:command :admit-job :job "a"} (:command %)) @submitted))
      (is (not-any? #(= "b" (:job (:command %))) @submitted))
      (is (< @syncs 5) "fifty-one commits behind is one pass, not fifty-one")
      (finally (deliver go true) (b/stop! buf)))))

(deftest an-admission-published-mid-pass-still-counts-against-its-cap
  ;; The pass reads a state from before A's admission was published; the admission — and, the second
  ;; time, A's end, its unit still open — lands in the queue while the pass is under way. B must not
  ;; take the one unit A holds.
  (doseq [ended? [false true]]
    (testing (if ended? "admitted, then ended" "admitted")
      (let [a0   (fire "a" 100 in-flight-1)
            job  (key (first (:jobs a0)))
            a1   (step! a0 {:command :admit-job :job job :now 110})
            a2   (cond-> a1 ended? (assoc-in [:jobs job :machine :state] :failed))
            b0   (fire "b" 200 in-flight-1)
            sync (promise), go (promise), submitted (atom [])
            buf  (b/start {:submit #(swap! submitted conj %) :spec-fn (constantly nil)
                           :machine {:sync! (fn [_] (deliver sync true) (deref go 5000 nil))
                                     :hold! (constantly true)}})]
        (try
          (b/changed! buf [{:ws "work:p/a" :pos 1 :state a0} {:ws "work:p/b" :pos 2 :state b0}])
          (is (deref sync 5000 false))
          (b/changed! buf [{:ws "work:p/a" :pos 3 :state a2}])
          (deliver go true)
          (Thread/sleep 300)
          (is (not-any? #(and (= "work:p/b" (:ws %)) (= :admit-job (:command (:command %)))) @submitted))
          (finally (deliver go true) (b/stop! buf)))))))

(deftest a-stop-behind-a-backlog-is-heard-once-what-came-before-it-is-decided
  (let [s   (fire "a" 100 nil)
        submitted (atom [])
        go  (promise)
        buf (b/start {:submit #(swap! submitted conj %) :spec-fn (constantly nil)
                      :machine {:sync! (fn [_] (deref go 5000 nil)) :hold! (constantly true)}})]
    (b/changed! buf [{:ws "work:p/z" :pos 1 :state d/empty-state}])
    (Thread/sleep 50)
    (b/changed! buf [{:ws "work:p/a" :pos 2 :state s}])
    (b/stop! buf)
    (b/changed! buf [{:ws "work:p/b" :pos 3 :state (fire "b" 100 nil)}])
    (deliver go true)
    (.join ^Thread (:thread buf) 5000)
    (is (not (.isAlive ^Thread (:thread buf))))
    (is (= ["work:p/a"] (distinct (keep #(when (= :admit-job (:command (:command %))) (:ws %)) @submitted))))))

(deftest the-machine-port-takes-one-lease-per-key-never-nested-by-thread
  (let [calls (atom [])
        port  (#'nido.core.release/machine-port (constantly nil))]
    (with-redefs [nido.platform.admission/try-admit! (fn [_ opts] (swap! calls conj (dissoc opts :key)) {:id (str "L" (count @calls))})]
      (is (true? ((:hold! port) "k1" {:kind :agent-run})))
      (is (true? ((:hold! port) "k1" {:kind :agent-run})) "dispatched again before its admission was published")
      (is (true? ((:hold! port) "k2" {:kind :agent-run :parent "k1"}))))
    (is (= [{:nest? false} {:nest? false :nested-in "L1"}] @calls)
        "one lease for k1, and k2 nested in k1's alone")))

(deftest a-child-is-nested-in-its-owner-s-lease-a-core-before-took
  ;; [nested-work-runs-on-its-allocation]: a core that started again takes a child's lease before
  ;; any sync adopted its owner's, which still holds on the gate.
  (let [calls (atom [])
        home  (nido.core.release/nido-home)
        port  (#'nido.core.release/machine-port (constantly nil))]
    (with-redefs [nido.platform.admission/keyed     (fn [k] (when (= k (str home "#k1")) {:id "L-owner" :kind :agent-run}))
                  nido.platform.admission/try-admit! (fn [_ opts] (swap! calls conj opts) {:id "L-child"})]
      (is (true? ((:hold! port) "k2" {:kind :agent-run :parent "k1"}))))
    (is (= "L-owner" (:nested-in (first @calls))) "nested in the owner's lease the gate still holds")))

(deftest the-machine-port-asks-the-gate-in-the-class-the-dispatcher-stamped
  (let [calls (atom [])
        port  (#'nido.core.release/machine-port (constantly nil))]
    (with-redefs [nido.platform.admission/try-admit! (fn [_ opts] (swap! calls conj (:class opts)) {:id (str "L" (count @calls))})]
      ((:hold! port) "k1" {:kind :agent-run :class :person})
      ((:hold! port) "k2" {:kind :agent-run :class :background}))
    (is (= [:person :background] @calls))))

(deftest the-machine-port-raises-a-job-s-cpu-to-what-its-type-measured-unless-declared
  (let [calls (atom [])
        port  (#'nido.core.release/machine-port {:agent 350 :fukan-check 120})]
    (with-redefs [nido.platform.admission/try-admit! (fn [_ opts] (swap! calls conj (:cpu opts)) {:id (str "L" (count @calls))})]
      ((:hold! port) "k1" {:kind :agent-run :type :agent :cpu 200})
      ((:hold! port) "k2" {:kind :agent-run :type :fukan-check :cpu 300})
      ((:hold! port) "k3" {:kind :agent-run :type :test-suite :cpu 100 :declared? true})
      ((:hold! port) "k4" {:kind :agent-run :type :agent}))
    (is (= [350 300 100 nil] @calls)
        "raised to the measured figure, never lowered; a declared figure as it is; no CPU Request, none")))

(deftest the-measured-cpu-is-read-once-per-window-for-every-type
  (let [reads (atom 0)
        row   (fn [t v] {:type t :usage {:cpu-pct {:value v :partial true}}})
        of    (#'nido.core.release/measured-cpu
               (fn [_ _] (swap! reads inc) (into (mapcat #(vector (row :test-suite %) (row :fukan-check %)) [500 510 520 530 540])
                                                 [(row :agent 900)])))]
    (is (= 540 (of :test-suite)) "five partial peaks raise it to their 95th percentile")
    (is (= 200 (of :fukan-check)) "a fukan check keeps its static figure whatever its peaks")
    (is (= 200 (of :agent)) "one row is too few: the static figure")
    (is (= 100 (of :landing)) "a type with no rows: the default")
    (is (= 1 @reads) "the rows are read once for every type")))

(deftest the-machine-port-takes-a-lease-for-a-running-job-it-holds-none-for
  ;; A core restarted under Jobs whose Launchers survive: they are admitted, so dispatch never asks
  ;; :hold! for them, and their leases ended with the old core.
  (let [ws    (assoc d/empty-state :identity {:project :p :created-at "2026-12-10T00:00:00Z"})
        own   {:kind :workstream :id "p/ws-1"}
        s     (-> ws
                  (step! {:command :open-job :job "p" :type :review :owner own :budget-ms 60000 :spec {} :now 100})
                  (step! {:command :admit-job :job "p" :now 110})
                  (step! {:command :open-job :job "c" :type :review-judge :owner {:kind :job :id "p"}
                          :budget-ms 60000 :spec {} :now 120})
                  (step! {:command :admit-job :job "c" :now 130}))
        desired (#'b/machine-held {"p/ws-1" {:state s}})
        calls (atom [])
        starve? (atom true)
        port  (#'nido.core.release/machine-port (constantly nil))]
    (is (= {"p/ws-1/p/1" {:kind :agent-run :type :review :class :unit :arrival 100 :cpu 100}
            "p/ws-1/c/1" {:kind :agent-run :type :review-judge :class :unit :arrival 120 :cpu 50 :parent "p/ws-1/p/1"}} desired)
        "each running Job's lease, with its class, its CPU and the lease of the Job owning it")
    (with-redefs [nido.platform.admission/try-admit!
                  (fn [_ opts] (swap! calls conj (dissoc opts :key))
                    (if @starve? {:starved "full"} {:id (str "L" (count @calls))}))]
      ((:sync! port) desired)
      (is (= 2 (count @calls)) "the gate is asked for both")
      (reset! calls [])
      (reset! starve? false)
      ((:sync! port) desired)
      (is (= [{:nest? false :class :unit :arrival 100 :cpu 100} {:nest? false :class :unit :arrival 120 :nested-in "L1" :cpu 50}] @calls)
          "a starved one is asked again at the next sync; the owner's first, the child nested in it")
      ((:sync! port) desired)
      (is (= 2 (count @calls)) "a lease held is not taken twice"))))

(deftest a-running-job-whose-lease-was-lost-is-never-ended-for-one-the-gate-calls-impossible
  ;; round 12, decision 18: the gate's :never-fits ends a Job that waits, and only that
  (let [s     (-> (assoc d/empty-state :identity {:project :p :created-at "2026-12-10T00:00:00Z"})
                  (step! {:command :open-job :job "p" :type :review :owner {:kind :workstream :id "p/ws-1"}
                          :budget-ms 60000 :spec {} :now 100})
                  (step! {:command :admit-job :job "p" :now 110}))
        states {"p/ws-1" {:state s}}
        asked  (atom 0)
        port   (#'nido.core.release/machine-port (constantly nil))]
    (with-redefs [nido.platform.admission/try-admit! (fn [_ _] (swap! asked inc) {:starved "never" :never-fits "never"})]
      ((:sync! port) (#'b/machine-held states))
      ((:sync! port) (#'b/machine-held states))
      (is (= 2 @asked) "asked for again at each sync, and nothing thrown")
      (is (empty? (remove nil? (#'b/dispatch states 200 (:hold! port)))) "no command for it"))
    (is (= :job-not-waiting
           (get-in (d/decide s {:command :expire-job :job "p" :clock :never-fits :why "never" :now 200}) [:refused :reason])))))

(deftest a-core-that-starts-again-adopts-the-leases-a-core-before-it-took
  ;; The stopped core: its Jobs' leases name their Enclosures, so they outlived it on the gate. The
  ;; core after it finds each under its key and takes none of them again.
  (let [calls    (atom [])
        held     {"k1" {:id "L-old" :kind :agent-run :container {:enclosure "e1"}}}
        port     (#'nido.core.release/machine-port (constantly nil))
        home     (nido.core.release/nido-home)]
    (with-redefs [nido.platform.admission/keyed     (fn [k] (get held (subs k (inc (count home)))))
                  nido.platform.admission/try-admit! (fn [_ opts] (swap! calls conj opts) {:id "L-new"})
                  nido.platform.admission/contain!   (fn [l c] (swap! calls conj [:contain c]) (assoc l :container c))
                  nido.platform.enclosure/made-here? (constantly true)
                  nido.platform.enclosure/members    (fn [_ id] {:members (if (= "e2" id) [4242] [])})]
      (is (true? ((:hold! port) "k1" {:kind :agent-run})) "held: the lease the core before it took")
      ((:sync! port) {"k1" {:kind :agent-run :enclosure "e1"}})
      (is (empty? @calls) "admitted once, by the core before; its Enclosure already named")
      ((:hold! port) "k2" {:kind :agent-run})
      (is (= (str home "#k2") (:key (first @calls))) "a new lease is taken under the clutch's key")
      ((:sync! port) {"k1" {:kind :agent-run :enclosure "e1"} "k2" {:kind :agent-run :enclosure "e2"}})
      (is (= [:contain {:enclosure "e2"}] (second @calls)) "a running Job's Enclosure is named once")
      ((:sync! port) {"k1" {:kind :agent-run :enclosure "e1"} "k2" {:kind :agent-run :enclosure "e2"}})
      (is (= 2 (count @calls)) "and never again"))))

(deftest an-enclosure-is-named-only-once-a-process-runs-in-it
  ;; An empty Enclosure reads as ended: until its Attempt's first process runs in it, the lease
  ;; names none, and holds while this dispatcher does.
  (let [contained (atom [])
        members   (atom [])
        port      (#'nido.core.release/machine-port (constantly nil))]
    (with-redefs [nido.platform.admission/keyed      (constantly nil)
                  nido.platform.admission/try-admit! (fn [_ _] {:id "L1"})
                  nido.platform.admission/contain!   (fn [l c] (swap! contained conj c) (assoc l :container c))
                  nido.platform.enclosure/made-here? (constantly true)
                  nido.platform.enclosure/members    (fn [_ _] {:members @members})]
      ((:hold! port) "k1" {:kind :agent-run})
      ((:sync! port) {"k1" {:kind :agent-run :enclosure "e1"}})
      (is (empty? @contained) "no process in it yet: not named")
      (reset! members [4242])
      (Thread/sleep 5100)
      ((:sync! port) {"k1" {:kind :agent-run :enclosure "e1"}})
      (is (= [{:enclosure "e1"}] @contained) "named once its first process runs"))))

(deftest an-attempt-s-enclosure-is-awaited-on-its-lease-before-its-record-is-answered
  ;; A process starts in the Enclosure only once its Attempt's record is answered committed: named
  ;; as awaited by then, the lease holds through a core that stops before a sync names it.
  (let [contained (atom [])
        port      (#'nido.core.release/machine-port (constantly nil))
        submit    (#'nido.core.release/attempt-awaited
                   (fn [env] (let [p (promise)]
                               (deliver p (if (= "refuse" (get-in env [:command :job]))
                                            {:refused {:reason :stale-attempt}}
                                            {:events [{:event :attempt-recorded :at 1}]}))
                               p))
                   (:expect! port))]
    (with-redefs [nido.platform.admission/keyed      (constantly nil)
                  nido.platform.admission/try-admit! (fn [_ opts] {:id (str "L-" (:key opts))})
                  nido.platform.admission/contain!   (fn [l c] (swap! contained conj [(:id l) c]) l)]
      ((:hold! port) "p/ws-1/j/1" {:kind :fukan})
      ((:hold! port) "p/ws-1/j/2" {:kind :fukan})
      ((:hold! port) "p/ws-1/jj/1" {:kind :fukan})
      (is (:events @(submit {:ws "p/ws-1" :command {:command :record-attempt :job "j" :attempt 1
                                                    :enclosure "e1"}})))
      (is (= [[(str "L-" (nido.core.release/nido-home) "#p/ws-1/j/2") {:enclosure "e1" :awaiting? true}]]
             @contained)
          "the Job's latest lease awaits the Enclosure, before the record is answered")
      (reset! contained [[:earlier]])
      @(submit {:ws "p/ws-1" :command {:command :record-attempt :job "refuse" :attempt 1 :enclosure "e2"}})
      @(submit {:ws "p/ws-1" :command {:command :admit-job :job "jj"}})
      (is (= 1 (count @contained)) "a refused record, or any other command, names nothing"))))

(deftest an-attempt-s-record-is-refused-where-its-lease-cannot-await-the-enclosure
  ;; The answer lets the launcher start the process: a lease handoff that failed must not.
  (let [sent   (atom [])
        submit (#'nido.core.release/attempt-awaited
                (fn [env] (swap! sent conj env)
                  (doto (promise) (deliver {:events [{:event :attempt-recorded :at 1}]})))
                (fn [_ _ _] (throw (ex-info "the gate refused the write" {}))))
        o      @(submit {:ws "p/ws-1" :command {:command :record-attempt :job "j" :attempt 1
                                                :enclosure "e1"}})]
    (is (= :lease-not-awaited (get-in o [:refused :reason])) "answered refused, never committed")
    (is (not (seq (:events o))))
    (let [{:keys [key ws command]} (second @sent)]
      (is (= ["outcome/p/ws-1/j/1" "p/ws-1"] [key ws]))
      (is (= {:command :record-outcome :job "j" :attempt 1 :outcome :failed}
             (dissoc command :detail))
          "the committed Attempt is ended, so its Job is not left running with no process")
      (is (= :resource-exhausted (get-in command [:detail :reason]))
          "for want of the host's resources: tried again later, not counted against its work"))))

(deftest a-lease-an-attempt-claimed-is-not-withdrawn-under-it
  ;; The dispatcher's pass can take a lease a minute before its admission's commit reaches the
  ;; states a sync is handed. An Attempt recorded meanwhile claims the lease as it names its
  ;; Enclosure, and a sync that runs then, the lease past its grace and its Job not yet among the
  ;; running, does not withdraw it under that naming — which read "holds no longer" and refused
  ;; the Attempt (`lease-not-awaited`).
  (let [released (atom [])
        contained (atom [])
        port     (with-redefs [nido.core.policy/of (fn [path] (if (= path [:machine :lease-grace-ms]) 1000 100))]
                   (#'nido.core.release/machine-port (constantly nil)))]
    (with-redefs [nido.platform.admission/keyed      (constantly nil)
                  nido.platform.admission/try-admit! (fn [_ {:keys [key]}] {:id (str "L-" key)})
                  nido.platform.admission/release!   (fn [l] (swap! released conj (:id l)) nil)
                  nido.platform.admission/contain!   (fn [l c] (swap! contained conj [(:id l) c]) l)
                  nido.platform.enclosure/members    (fn [_ _] {:members []})]
      ((:hold! port) "p/ws-1/claimed/1" {:kind :agent-run})
      ((:hold! port) "p/ws-1/unclaimed/1" {:kind :agent-run})
      (Thread/sleep 1100)
      ((:sync! port) {})
      (is (= [] @released)
          "the pass that took them went on past the grace before it submitted their admissions: the first sync after it withdraws neither")
      ;; Past a grace of a second: the claim, not a sync that came quickly, is what keeps it.
      (Thread/sleep 1100)
      ((:expect! port) "p/ws-1" "claimed" "e1")
      ((:sync! port) {})
      (is (= 1 (count @contained)) "the claimed lease awaits its Enclosure")
      (is (= [(str "L-" (nido.core.release/nido-home) "#p/ws-1/unclaimed/1")] @released)
          "an unclaimed lease past its grace and wanted by no running Job is withdrawn")
      (testing "once a sync has seen it running and it is wanted no longer, it is withdrawn too"
        ((:sync! port) {"p/ws-1/claimed/1" {:kind :agent-run}})
        ((:sync! port) {})
        (is (= 2 (count @released)))))))

(deftest an-attempt-started-while-its-lease-is-withdrawn-takes-one-of-its-own
  ;; Row 8 of the live round: a sync let go of a lease and was still taking it off the gate when the
  ;; Attempt it was taken for began. The start found it on the gate, went on under it, and was refused
  ;; once it was gone: "holds no longer".
  (let [gate     (atom {})
        n        (atom 0)
        port     (with-redefs [nido.core.policy/of (fn [path] (if (= path [:machine :lease-grace-ms]) 100 100))]
                   (#'nido.core.release/machine-port (constantly nil) (fn [_] {"p/ws-1/j/1" {:kind :agent-run}})))
        withdrawing (promise)]
    (with-redefs [nido.platform.admission/keyed      (fn [k] (some #(when (= k (:key %)) %) (vals @gate)))
                  nido.platform.admission/try-admit! (fn [_ {:keys [key]}] (let [l {:id (str "L" (swap! n inc)) :key key}]
                                                                             (swap! gate assoc (:id l) l) l))
                  nido.platform.admission/release!   (fn [l] (deliver withdrawing true) (Thread/sleep 300) (swap! gate dissoc (:id l)) nil)
                  nido.platform.admission/contain!   (fn [l _] (if (@gate (:id l)) l (throw (ex-info (str (:id l) " holds no longer") {}))))
                  nido.platform.enclosure/members    (fn [_ _] {:members []})]
      ((:hold! port) "p/ws-1/j/1" {:kind :agent-run})
      (let [syncs (future (dotimes [_ 3] (Thread/sleep 150) ((:sync! port) {})))]
        (is (true? (deref withdrawing 5000 nil)) "unwanted past its grace, it is withdrawn")
        ((:admit! port) "p/ws-1" "j")
        (Thread/sleep 400)
        (is (nil? (try ((:expect! port) "p/ws-1" "j" "e1") nil (catch Exception e (ex-message e))))
            "its Attempt goes on under a lease that holds")
        (is (= ["L2"] (keys @gate)))
        @syncs))))

(deftest an-awaited-enclosure-is-named-once-a-process-runs-in-it-with-no-sync
  ;; Naming waits on no commit: a process that starts after the last sync still has its Enclosure
  ;; named on its lease, so the lease names it before a core that stops could leave it unnamed.
  (let [contained (atom [])
        members   (atom [])
        port      (with-bindings {#'nido.core.release/*probe-ms* 50}
                    (#'nido.core.release/machine-port (constantly nil)))]
    (with-redefs [nido.platform.admission/keyed      (constantly nil)
                  nido.platform.admission/try-admit! (fn [_ _] {:id "L1"})
                  nido.platform.admission/contain!   (fn [l c] (swap! contained conj c) l)
                  nido.platform.enclosure/made-here? (constantly true)
                  nido.platform.enclosure/members    (fn [_ _] {:members @members})]
      ((:hold! port) "p/ws-1/j/0" {:kind :fukan})
      ((:expect! port) "p/ws-1" "j" "e1")
      (Thread/sleep 200)
      (is (= [{:enclosure "e1" :awaiting? true}] @contained) "awaited, not named: no process yet")
      (reset! members [4242])
      (Thread/sleep 300)
      (is (= [{:enclosure "e1" :awaiting? true} {:enclosure "e1"}] @contained)
          "named once its first process runs, by no sync")
      (Thread/sleep 200)
      (is (= 2 (count @contained)) "and never again"))))

(deftest an-attempt-the-port-holds-no-lease-for-is-admitted-before-it-is-answered
  ;; [bypass-is-closed]: a core that started again under a Job whose lease a core before it took
  ;; and lost is asked to name its Attempt's Enclosure before any sync has taken its lease.
  ;; Which Jobs hold one is read off the stream's committed state, which holds the Attempt's
  ;; record, never off the last sync, whose snapshot can omit a Job it was not yet handed.
  (let [contained (atom [])
        starve?   (atom true)
        committed (atom {})
        ;; its await probe never fires within the run: no other test's redefinitions reach it
        port      (with-bindings {#'nido.core.release/*probe-ms* 3600000}
                    (#'nido.core.release/machine-port (constantly nil) (fn [ws] (get @committed ws {}))))]
    (with-redefs [nido.platform.admission/keyed      (constantly nil)
                  nido.platform.admission/try-admit! (fn [_ _] (if @starve? {:starved "full"} {:id "L1"}))
                  nido.platform.admission/contain!   (fn [l c] (swap! contained conj [(:id l) c]) l)
                  nido.platform.enclosure/members    (fn [_ _] {:members []})]
      (testing "with no committed state to read, it is refused at once: nothing waits once the Attempt's clock runs"
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"nothing reads whether"
                              ((:expect! (#'nido.core.release/machine-port (constantly nil))) "p/ws-1" "j" "e1"))))
      ;; a sync that has not yet been handed the recovered stream says nothing of the Job
      ((:sync! port) {})
      (reset! committed {"p/ws-1" {"p/ws-1/j/1" {:kind :agent-run}}})
      (testing "a Job the gate cannot admit at once: refused, never started unadmitted — though the last sync omitted it"
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"did not admit"
                              ((:expect! port) "p/ws-1" "j" "e1")))
        (is (empty? @contained)))
      (testing "admitted, its lease awaits the Enclosure before the record is answered"
        (reset! starve? false)
        ((:expect! port) "p/ws-1" "j" "e1")
        (is (= [["L1" {:enclosure "e1" :awaiting? true}]] @contained)))
      (testing "a Job with no machine-scope Request holds no lease, and its Attempt starts as it is"
        (is (nil? ((:expect! port) "p/ws-1" "nolease" "e2")))
        (is (= 1 (count @contained)))))))

(deftest a-job-the-gate-does-not-admit-before-its-record-is-recorded-nothing
  ;; [bypass-is-closed]: a Job whose lease a core before this one took and lost is admitted before
  ;; its Attempt's record is submitted. Refused there, nothing commits — no Attempt to start
  ;; unadmitted, none ended to fail a unit's or a client's Job for good — and its starter, told
  ;; :not-admitted, starts it again later.
  (let [sent      (atom [])
        starve?   (atom true)
        contained (atom [])
        port      (with-bindings {#'nido.core.release/*probe-ms* 3600000}
                    (#'nido.core.release/machine-port (constantly nil)
                     (fn [ws] (get {"p/ws-1" {"p/ws-1/j/1" {:kind :agent-run}}} ws {}))))
        submit    (#'nido.core.release/attempt-awaited
                   (fn [env] (swap! sent conj env)
                     (doto (promise) (deliver {:events [{:event :attempt-recorded :at 1}]})))
                   (:expect! port)
                   (:admit! port))]
    (with-redefs [nido.platform.admission/keyed      (constantly nil)
                  nido.platform.admission/try-admit! (fn [_ _] (if @starve? {:starved "full"} {:id "L1"}))
                  nido.platform.admission/contain!   (fn [l c] (swap! contained conj [(:id l) c]) l)
                  nido.platform.enclosure/members    (fn [_ _] {:members []})]
      (let [o @(submit {:ws "p/ws-1" :command {:command :record-attempt :job "j" :attempt 1 :enclosure "e1"}})]
        (is (= :not-admitted (get-in o [:refused :reason])) "refused, as not admitted")
        (is (empty? @sent) "nothing submitted: no Attempt recorded, none ended")
        (is (empty? @contained)))
      (reset! starve? false)
      (let [o @(submit {:ws "p/ws-1" :command {:command :record-attempt :job "j" :attempt 1 :enclosure "e1"}})]
        (is (seq (:events o)) "admitted, its record is submitted and answered")
        (is (= 1 (count @sent)))
        (is (= [["L1" {:enclosure "e1" :awaiting? true}]] @contained)
            "the lease taken before the record awaits its Enclosure"))
      (testing "a Job with no machine-scope Request is recorded as it is"
        (is (seq (:events @(submit {:ws "p/ws-1" :command {:command :record-attempt :job "none"
                                                            :attempt 1 :enclosure "e2"}})))))))
  (testing "a lease that cannot await the Enclosure refuses the record before it commits: no Attempt is ended to fail a unit's or a client's Job for good"
    (let [sent   (atom [])
          submit (#'nido.core.release/attempt-awaited
                  (fn [env] (swap! sent conj env)
                    (doto (promise) (deliver {:events [{:event :attempt-recorded :at 1}]})))
                  (fn [_ _ _] (throw (ex-info "the gate refused the write" {})))
                  (fn [_ _] "p/ws-1/j/1"))
          o      @(submit {:ws "p/ws-1" :command {:command :record-attempt :job "j" :attempt 1 :enclosure "e1"}})]
      (is (= :not-admitted (get-in o [:refused :reason])))
      (is (empty? @sent) "nothing submitted: no record, no outcome"))))

(deftest a-lost-lease-taken-before-a-sync-nests-in-its-parent-s-lease-on-the-gate
  ;; [nested-work-runs-on-its-allocation]: a core that started again, before any sync adopted the
  ;; parent's lease, takes a child's lease nested in the parent's as the gate still holds it.
  (let [asked (atom [])
        port  (with-bindings {#'nido.core.release/*probe-ms* 3600000}
                (#'nido.core.release/machine-port
                 (constantly nil)
                 (fn [_] {"p/ws-1/child/1" {:kind :agent-run :parent "p/ws-1/parent/1"}
                          "p/ws-1/parent/1" {:kind :agent-run}})))
        home  (nido.core.release/nido-home)]
    (with-redefs [nido.platform.admission/keyed      (fn [k] (when (= k (str home "#p/ws-1/parent/1")) {:id "LP"}))
                  nido.platform.admission/try-admit! (fn [_ opts] (swap! asked conj opts) {:id "LC"})
                  nido.platform.admission/contain!   (fn [l _] l)]
      ((:admit! port) "p/ws-1" "child")
      (is (= "LP" (:nested-in (first @asked))) "nested in its parent's live lease"))))

(deftest a-job-waiting-on-memory-is-asked-for-again-on-a-timer
  (is (#'b/memory-waiting? {"work:p/a" {:state (fire "a" 100 nil)}}))
  (is (not (#'b/memory-waiting? {})))
  (let [s (fire "a" 100 nil)
        j (key (first (:jobs s)))]
    (is (not (#'b/memory-waiting? {"work:p/a" {:state (step! s {:command :admit-job :job j :now 100})}}))
        "admitted, it waits on nothing")))

(deftest the-same-job-id-in-two-streams-is-admitted-under-two-keys
  (let [states {"work:p/x" {:state (fire "a" 100 nil)}
                "work:p/y" {:state (fire "a" 200 nil)}}
        ds (remove nil? (#'b/dispatch states 300 (constantly true)))]
    (is (= 2 (count ds)) "each stream's Job is admitted")
    (is (= 2 (count (set (map :key ds)))) "under a key of its own: the writer answers a repeated key as it was")))

;; ── the catalogue's exclusives ───────────────────────────────────────────────

(def ^:private sweep {:exclusive ["improvement-sweep"]})

(defn- dispatched [states now hold!]
  (mapv (juxt :ws (comp :command :command)) (remove nil? (#'b/dispatch states now hold!))))

(deftest an-exclusive-admits-one-and-keeps-the-next-waiting-until-its-holder-is-over
  ;; [exclusive-not-capacity]: two fires naming the sweep's slot are admitted one at a time.
  (let [states {"work:p/a" {:state (fire "a" 100 sweep)}
                "work:p/b" {:state (fire "b" 200 sweep)}}]
    (is (= {:resource "improvement-sweep" :amount 1}
           (last (get-in (first (vals (get-in states ["work:p/a" :state :jobs]))) [:machine :requests])))
        "a fire's Job requests the exclusive its limits name")
    (let [ds (remove nil? (#'b/dispatch states 300 (constantly true)))
          s1 (apply-all states 300 ds)]
      (is (= [["work:p/a" :admit-job] ["work:p/b" :starve-job]] (mapv (juxt :ws (comp :command :command)) ds))
          "the older is admitted; the other is Starved, never refused")
      (is (empty? (dispatched s1 400 (constantly true))) "while the slot is held, nothing moves")
      (let [job (key (first (get-in s1 ["work:p/a" :state :jobs])))
            s2  (update-in s1 ["work:p/a" :state] step! {:command :record-outcome :job job :attempt 1
                                                         :outcome :completed :now 500})]
        (is (not= :open (get-in s2 ["work:p/a" :state :units "a" :status])) "its Job's end is its run's")
        (is (= [["work:p/b" :admit-job]] (dispatched s2 600 (constantly true)))
            "its run over, the slot is the next's")))))

(defn- ws-unit
  "A workstream's state with unit u open under `limits` and its session up."
  [limits]
  (-> (assoc d/empty-state :identity {:project :p :created-at "2026-12-10T00:00:00Z"})
      (step! {:command :open-unit :unit "u" :project "p" :goal "g" :limits limits})
      (step! {:command :record-provision-outcome :unit "u" :attempt "up" :want :up :outcome :done :cwd "/w"})))

(deftest a-workstream-between-its-jobs-holds-no-exclusive
  ;; [exclusive-not-capacity]: an exclusive is its Job's, so a workstream waiting on anything keeps
  ;; no other work waiting.
  (let [sweep {:exclusive ["improvement-sweep"]}
        ws    (-> (ws-unit sweep)
                  (step! {:command :start-job :job "t" :unit "u" :spec spec :now 100})
                  (step! {:command :admit-job :job "t" :now 110}))
        other {:state (fire "b" 300 sweep)}
        next-of #(dispatched {"p/ws" {:state %} "work:p/b" other} 400 (constantly true))]
    (is (= [["work:p/b" :starve-job]] (next-of ws)) "while its Job runs, it is held")
    (is (= [["work:p/b" :admit-job]]
           (next-of (step! ws {:command :record-outcome :job "t" :attempt 1 :outcome :completed :now 200})))
        "its Job ended, it is free, though the workstream is open")
    (is (= [["work:p/b" :admit-job]]
           (next-of (step! ws {:command :record-outcome :job "t" :attempt 1 :outcome :asked :now 200
                               :call {:id "c" :question "Go?"}})))
        "its Job Held on the person, it is free")))

(deftest an-ask-that-cancels-a-queued-job-costs-its-unit-no-place-in-line
  (let [ready   {:question "Wait for it?" :explored "It waits." :after "Started on your answer."
                 :options [{:option "Yes" :consequence "It waits."} {:option "No" :consequence "It ends."}]}
        ask     (fn [s n now]
                  (-> s
                      (step! {:command :open-unit :unit (str "asker" n) :project "p" :goal "g"})
                      (step! {:command :record-provision-outcome :unit (str "asker" n) :attempt (str "up" n)
                              :want :up :outcome :done :cwd "/w2"})
                      (step! {:command :start-job :job (str "q" n) :unit (str "asker" n) :spec spec :now now})
                      (step! {:command :admit-job :job (str "q" n) :now now})
                      (step! {:command :record-outcome :job (str "q" n) :attempt 1 :outcome :asked :now now
                              :call {:id "c" :question "Go?"}})
                      (step! {:command :raise-operator-ask :ask (str "a" n) :binds [(str "q" n)] :concerns "u"
                              :content ready :now now})
                      (step! {:command :answer-operator-ask :ask (str "a" n) :answer "Yes" :by :person})))
        start   (fn [s job now] (step! s {:command :start-job :job job :unit "u" :spec spec :now now}))
        job     (fn [s id] (get-in s [:jobs id]))
        queued  (-> (ws-unit nil) (start "t1" 100) (ask 1 200))
        again   (start queued "t2" 500)
        thrice  (-> again (ask 2 600) (start "t3" 900))]
    (is (= [:cancelled :concerned-ask] ((juxt :status :ended-by) (job queued "t1"))) "the ask cancels it still")
    (is (= 100 (d/arrival (job again "t2"))) "the unit's next job stands where it stood")
    (is (= 500 (get-in (job again "t2") [:machine :opened-at])) "and says when it was itself opened")
    (is (= 100 (d/arrival (job thrice "t3"))) "asked twice, its place is still the first")
    (is (= ["p/ws" "work:p/b"]
           (mapv first (filter #(= :admit-job (second %))
                               (dispatched {"work:p/b" {:state (assoc (fire "b" 300 nil) :identity {:project :p})}
                                            "p/ws"     {:state (-> (ws-unit nil) (start "t1" 100) (ask 1 200) (start "t2" 500)
                                                                   (update :jobs dissoc "q1"))}}
                                           1000 (constantly true)))))
        "it goes ahead of a job opened after the first and before the second")
    (testing "a job that had begun leaves no place: its wait was spent"
      (let [ran (-> (ws-unit nil) (start "t1" 100) (step! {:command :admit-job :job "t1" :now 110})
                    (ask 1 200) (start "t2" 500))]
        (is (= 500 (d/arrival (job ran "t2"))))))))

(deftest an-exclusive-scoped-per-cause-is-one-per-cause
  (let [cause #(hash-map :exclusive [(str "recovery/" %)])
        states {"work:p/a" {:state (fire "a" 100 (cause "jvm"))}
                "work:p/b" {:state (fire "b" 200 (cause "jvm"))}
                "work:p/c" {:state (fire "c" 300 (cause "disk"))}}]
    (is (= [["work:p/a" :admit-job] ["work:p/b" :starve-job] ["work:p/c" :admit-job]]
           (dispatched states 400 (constantly true))))
    (is (= :limits-exclusive-not-in-the-catalogue
           (:reason (nth (d/step d/empty-state {:command :start-unit-of-work :now 1 :spec spec
                                                :unit-of-work {:id "x" :project "p" :goal "g" :trigger "t"
                                                               :limits {:exclusive ["anything"]}}})
                         2)))
        "a limit names only the catalogue's exclusives")))

(deftest a-job-is-admitted-on-all-of-its-requests-or-none
  ;; [whole-request-admission]: memory and an exclusive are taken together or not at all.
  (testing "the exclusive held elsewhere, the machine's memory is never asked"
    (let [a (fire "a" 100 sweep)
          a (step! a {:command :admit-job :job (key (first (:jobs a))) :now 100})
          asked (atom 0)]
      (is (= [["work:p/b" :starve-job]]
             (dispatched {"work:p/a" {:state a} "work:p/b" {:state (fire "b" 110 sweep)}} 200
                         (fn [& _] (swap! asked inc) true))))
      (is (zero? @asked))))
  (testing "its memory refused, it takes no exclusive: the next Job wanting it is admitted"
    ;; Jobs requesting no CPU, so the refused one keeps no younger one from the gate
    (let [hold!  (fn [k & _] (not (str/starts-with? k "work:p/a/")))
          no-cpu (fn [st] (update st :jobs update-vals
                                  (fn [t] (update-in t [:machine :requests]
                                                     #(filterv (fn [r] (not= "cpu" (:resource r))) %)))))]
      (is (= [["work:p/a" :starve-job] ["work:p/b" :admit-job]]
             (dispatched {"work:p/a" {:state (no-cpu (fire "a" 100 sweep))} "work:p/b" {:state (no-cpu (fire "b" 110 sweep))}}
                         200 hold!)))))
  (testing "a Job requesting CPU that the gate refused keeps the younger one from it altogether"
    (let [hold! (fn [k & _] (not (str/starts-with? k "work:p/a/")))]
      (is (= [["work:p/a" :starve-job] ["work:p/b" :starve-job]]
             (dispatched {"work:p/a" {:state (fire "a" 100 sweep)} "work:p/b" {:state (fire "b" 110 sweep)}}
                         200 hold!))))))

(defn- published-type
  "The JobType a publish from the dashboard runs its landing as in nido's runtime."
  []
  (let [asked (atom nil)]
    (with-redefs [nido.platform.enclosure.container/runtime? (constantly true)
                  nido.boot.jobs/background-runner (fn [type] (reset! asked type) (fn [_ _] {:answer (future nil)}))]
      ((:job! (#'nido.ui.chat-change/landing-job)) ["bb" "nido:land"] {:dir "/w"}))
    @asked))

(deftest a-landing-holds-the-merge-lane
  (let [op    "operator:clutch"
        open  (fn [st job type now]
                (step! st {:command :open-job :job job :type type :owner {:kind :operator :id op}
                           :budget-ms 60000 :spec {} :now now :stream op}))
        st    (-> (step! d/empty-state {:command :open-operator :operator {:id op} :now 1})
                  (open "land-1" :landing 100) (open "land-2" :landing 110) (open "test-1" :test-suite 120))
        _     (is (= [d/memory-request {:resource "cpu" :amount 100} {:resource "merge-lane" :amount 1}]
                     (get-in st [:jobs "land-1" :machine :requests]))
                  "a landing requests the merge lane whoever opens it")
        ds    (remove nil? (#'b/dispatch {op {:state st}} 200 (constantly true)))]
    (is (= {"land-1" :admit-job "land-2" :starve-job "test-1" :admit-job}
           (into {} (map (juxt (comp :job :command) (comp :command :command))) ds))
        "one landing at a time; a Job of another type waits on no lane")
    (is (some #{{:resource "merge-lane" :amount 1}}
              (get-in (open st "settle-1" :landing-settle 130) [:jobs "settle-1" :machine :requests]))
        "main is read for a push by hand only where none can be on its way"))
  (testing "a landing published from the dashboard holds no lane, so the :landing Job it opens is admitted beside it"
    (let [op   "operator:clutch"
          open (fn [st job type now]
                 (step! st {:command :open-job :job job :type type :owner {:kind :operator :id op}
                            :budget-ms 60000 :spec {} :now now :stream op}))
          st   (-> (step! d/empty-state {:command :open-operator :operator {:id op} :now 1})
                   (open "outer" (published-type) 100))
          st   (step! st {:command :admit-job :job "outer" :now 110})
          ds   (remove nil? (#'b/dispatch {op {:state (open st "inner" :landing 120)}} 200 (constantly true)))]
      (is (= [["inner" :admit-job]] (map (juxt (comp :job :command) (comp :command :command)) ds)))))
  (testing "a Job the core starts whose spec names the type requests it as a client's does"
    (let [started  #(step! d/empty-state {:command :start-job :job "j" :unit nil :now 100
                                          :spec {:instructions "x" :job-type %}})
          lane?    (fn [st] (some #{"merge-lane"} (map :resource (get-in st [:jobs "j" :machine :requests]))))]
      (is (lane? (started :landing)))
      (is (not (lane? (started :agent)))))))

(deftest the-queues-read-what-the-dispatcher-counts-holders-and-waiters-in-its-order
  (let [states {"work:p/a" {:state (fire "a" 100 in-flight-1)}
                "work:p/b" {:state (fire "b" 200 in-flight-1)}
                "work:p/c" {:state (fire "c" 300 in-flight-1)}}
        s1     (apply-all states 400 (remove nil? (#'b/dispatch states 400 (constantly true))))
        qs     (into {} (map (juxt :resource identity)) (b/queues s1 450))
        cap    (qs "trigger:p/t")]
    (is (= {:capacity 1 :held 1} (select-keys cap [:capacity :held])))
    (is (= [["work:p/a" :unit]] (mapv (juxt :ws :by) (:holders cap)))
        "the fire's unit holds the trigger's one unit")
    (is (= [["work:p/b" 1 :starved 200] ["work:p/c" 2 :starved 300]]
           (mapv (juxt :ws :position :state :since) (:waiting cap)))
        "the two past the cap wait in arrival order, the order the dispatcher admits them in")
    (let [mem (qs "memory")]
      (is (:machine-scope? mem) "memory is the machine's gate's to count")
      (is (not (contains? mem :capacity)))
      (is (= ["work:p/a"] (mapv :ws (:holders mem))) "the running Job holds its memory lease")
      (is (= ["work:p/b" "work:p/c"] (mapv :ws (:waiting mem)))))
    (is (= :agent (:type (first (:holders cap)))) "each is named by its JobType")))

(deftest the-queues-number-waiters-by-class-as-the-dispatcher-asks-them
  ;; An older trigger fire (:background) and a younger workstream Job (:unit): the dispatcher asks
  ;; the unit's first, and the queue numbers it first.
  (let [ws     (-> (assoc d/empty-state :identity {:project :p :created-at "2026-12-10T00:00:00Z"})
                   (step! {:command :open-job :job "r" :type :review :owner {:kind :workstream :id "p/ws-1"}
                           :budget-ms 60000 :spec {} :now 200}))
        states {"work:p/a" {:state (fire "a" 100 nil)} "p/ws-1" {:state ws}}
        asked  (atom [])
        _      (#'b/dispatch states 300 (fn [k _] (swap! asked conj k) true))
        mem    (some #(when (= "memory" (:resource %)) %) (b/queues states 300))]
    (is (= ["p/ws-1" "work:p/a"] (mapv #(subs % 0 (.lastIndexOf ^String % "/" (dec (.lastIndexOf ^String % "/")))) @asked))
        "asked in class order")
    (is (= [["p/ws-1" 1 :unit] ["work:p/a" 2 :background]] (mapv (juxt :ws :position :class) (:waiting mem)))
        "numbered in the order it asks")))

(deftest the-queues-number-a-job-the-dispatcher-does-not-ask-for-after-those-it-does
  (let [ws     (fn [job at]
                 (-> (assoc d/empty-state :identity {:project :p :created-at "2026-12-10T00:00:00Z"})
                     (step! {:command :open-job :job job :type :review :owner {:kind :workstream :id "p/ws"}
                             :budget-ms 60000 :spec {} :now at})))
        ;; the older Job is a unit's whose unknown has not settled
        barred (-> (ws "old" 100)
                   (assoc-in [:jobs "old" :unit] "u")
                   (assoc-in [:units "u" :unknowns] {"x" {}}))
        states {"p/ws-1" {:state barred} "p/ws-2" {:state (ws "young" 200)}}
        asked  (atom [])
        _      (doall (#'b/dispatch states 300 (fn [k _] (swap! asked conj k) true)))
        mem    (some #(when (= "memory" (:resource %)) %) (b/queues states 300))]
    (is (= 1 (count @asked)))
    (is (re-find #"young" (first @asked)))
    (is (= [["young" 1] ["old" 2]] (mapv (juxt :job :position) (:waiting mem)))
        "what the queue calls next is what the gate is asked for next")))

;; ── CPU on the machine's gate ────────────────────────────────────────────────

(defn- client-job
  "`st` with a client Job `job` of `type` opened at `now` under `owner`, requesting `cpu` where given."
  [st job type owner now & [cpu]]
  (step! st (cond-> {:command :open-job :job job :type type :owner owner :budget-ms 60000 :spec {} :now now}
              cpu (assoc :cpu cpu))))

(deftest an-opener-declares-the-cpu-a-job-requests
  (let [ws (assoc d/empty-state :identity {:project :p :created-at "2026-12-10T00:00:00Z"})
        own {:kind :workstream :id "p/ws-1"}
        s  (-> ws (client-job "t" :test-suite own 100 150) (client-job "f" :fukan-check own 110))]
    (is (= {:resource "cpu" :amount 150 :declared? true}
           (some #(when (= "cpu" (:resource %)) %) (get-in s [:jobs "t" :machine :requests])))
        "a suite's shard count, as its opener declared it")
    (is (= {:resource "cpu" :amount 200}
           (some #(when (= "cpu" (:resource %)) %) (get-in s [:jobs "f" :machine :requests])))
        "else its JobType's static figure")))

(deftest an-opener-names-the-memory-cap-of-the-enclosure-a-job-runs-in
  ;; [request-is-the-kinds-peak]: what the gate requests for a kind it holds no measurement of
  (let [ws  (assoc d/empty-state :identity {:project :p :created-at "2026-12-10T00:00:00Z"})
        own {:kind :workstream :id "p/ws-1"}
        gib (* 1024 1024 1024)
        s   (-> ws
                (step! {:command :open-job :job "f" :type :fukan-check :owner own :budget-ms 60000
                        :spec {} :now 100 :memory-cap (* 8 gib)})
                (client-job "a" :agent own 110))
        mem #(some (fn [r] (when (= "memory" (:resource r)) r)) (get-in s [:jobs % :machine :requests]))]
    (is (= (* 8 gib) (:cap-bytes (mem "f"))) "the cap its opener named, on its memory Request")
    (is (not (contains? (mem "a") :cap-bytes)) "none where its opener named none")
    (is (= (* 8 gib) (:cap-bytes (#'b/machine-start s (get-in s [:jobs "f"]))))
        "and the start the machine's gate is asked for names it")
    (is (not (contains? (#'b/machine-start s (get-in s [:jobs "a"])) :cap-bytes)))))

(deftest the-machine-port-asks-the-gate-for-the-cap-its-job-runs-under
  (let [calls (atom [])
        port  (#'nido.core.release/machine-port (constantly nil))]
    (with-redefs [nido.platform.admission/try-admit! (fn [_ opts] (swap! calls conj (:cap-bytes opts)) {:id (str "L" (count @calls))})]
      ((:hold! port) "k1" {:kind :fukan :type :fukan-check :cap-bytes 8589934592})
      ((:hold! port) "k2" {:kind :agent-run :type :agent}))
    (is (= [8589934592 nil] @calls) "the Enclosure's cap where the Job names one; else the gate's own")))

(deftest a-job-that-declares-its-memory-is-admitted-for-it
  ;; decision 28: a CI Job was admitted for what an agent's run was measured at, 487 MB, whatever its
  ;; containers may take
  (let [gib (* 1024 1024 1024)
        own {:kind :workstream :id "p/ws-1"}
        s   (step! (assoc d/empty-state :identity {:project :p :created-at "2026-12-10T00:00:00Z"})
                   {:command :open-job :job "c" :type :test-suite :owner own :budget-ms 60000 :spec {} :now 100
                    :memory-cap (* 12 gib) :memory (* 29 gib)})
        start (#'b/machine-start s (get-in s [:jobs "c"]))
        asked (atom nil)]
    (is (= (* 29 gib) (:request-bytes start)))
    (with-redefs [nido.platform.admission/try-admit! (fn [_ opts] (reset! asked (:request-bytes opts)) {:id "L"})]
      ((:hold! (#'nido.core.release/machine-port (constantly nil))) "k" start))
    (is (= (* 29 gib) @asked) "the gate is asked for it, over what its kind was measured at")
    (let [runs (step! s {:command :admit-job :job "c" :now 110})
          held #(#'b/machine-held {"p/ws-1" {:state %}})]
      (is (= [(* 29 gib)] (map :request-bytes (vals (held runs)))))
      (doseq [end [:completed :failed :cancelled]]
        (is (= {} (held (step! runs {:command :record-outcome :job "c" :outcome end :now 120})))
            (str "one that ended " end " holds none of it"))))
    (is (nil? (:request-bytes (#'b/machine-start s (update-in (get-in s [:jobs "c"]) [:machine :requests]
                                                              (partial mapv #(dissoc % :declared?))))))
        "one that declares none is charged as before")))

(deftest an-explorer-is-admitted-as-its-own-kind
  (let [kinds (atom [])
        port  (#'nido.core.release/machine-port (constantly nil))]
    (with-redefs [nido.platform.admission/try-admit! (fn [kind _] (swap! kinds conj kind) {:id (str "L" (count @kinds))})]
      ((:hold! port) "k1" {:kind :agent-run :type :explorer})
      ((:hold! port) "k2" {:kind :agent-run :type :fukan-check})
      ((:hold! port) "k3" {:kind :agent-run :type :landing}))
    (is (= [:explorer :fukan :agent-run] @kinds) "never against what a check peaks at")))

(deftest a-lease-that-held-no-longer-as-its-enclosure-is-named-is-taken-anew
  ;; Its Attempt's process was seen only after the lease had ended: the Job runs, so it is admitted
  ;; again under its key rather than kept as leased by one the gate no longer holds.
  (let [taken (atom 0)
        port  (with-bindings {#'nido.core.release/*probe-ms* 3600000}
                (#'nido.core.release/machine-port (constantly nil)))]
    (with-redefs [nido.platform.admission/keyed      (constantly nil)
                  nido.platform.admission/try-admit! (fn [_ _] {:id (str "L" (swap! taken inc))})
                  nido.platform.admission/contain!   (fn [l c] (when (= "L2" (:id l)) (assoc l :container c)))
                  nido.platform.admission/release!   (constantly nil)
                  nido.platform.enclosure/made-here? (constantly true)
                  nido.platform.enclosure/members    (fn [_ _] {:members [4242]})]
      ((:hold! port) "k1" {:kind :fukan})
      (dotimes [_ 3]
        ((:sync! port) {"k1" {:kind :fukan :enclosure "e1"}})
        (Thread/sleep 5100))
      (is (= 2 @taken) "taken once more, and kept once its Enclosure is named"))))

(deftest a-job-the-gate-refused-cpu-is-not-overtaken-by-a-younger-one
  (let [ws  (assoc d/empty-state :identity {:project :p :created-at "2026-12-10T00:00:00Z"})
        own {:kind :workstream :id "p/ws-1"}
        s   (-> ws
                (client-job "p" :review own 50)
                (step! {:command :admit-job :job "p" :now 60})
                (client-job "big" :test-suite own 100 1300)
                (client-job "small" :review-judge own 110)
                (client-job "child" :fukan-check {:kind :job :id "p"} 120))
        asked (atom [])
        gate  (atom #{})
        hold! (fn [k start] (swap! asked conj k) (contains? @gate k))
        cmds  #(into {} (map (juxt (comp :job :command) (comp :command :command)))
                     (remove nil? (#'b/dispatch {"p/ws-1" {:state %}} 200 hold!)))]
    (is (= {"big" :starve-job "small" :starve-job "child" :starve-job} (cmds s)))
    (is (= ["p/ws-1/child/1"] @asked)
        "the nested one is asked first, since its parent waits on it; refused the whole machine, it
         keeps every Job behind it in the gate's order from the gate")
    (reset! asked [])
    (let [no-child (update s :jobs dissoc "child")]
      (is (= {"big" :starve-job "small" :starve-job} (cmds no-child)))
      (is (= ["p/ws-1/big/1"] @asked)
          "refused the whole machine, the big one keeps the younger Job from the gate"))
    (reset! asked [])
    (reset! asked [])
    (reset! gate #{"p/ws-1/big/1" "p/ws-1/small/1" "p/ws-1/child/1"})
    (is (= {"big" :admit-job "small" :admit-job "child" :admit-job} (cmds s))
        "once the gate takes it — as it always can, a request clamped and nothing reserving —
         the line moves on in the same pass")))

(deftest a-job-only-sessions-keep-out-holds-back-none-behind-it-that-fits
  ;; Through the real gate: 6 GiB free over the headroom and no lease that will end, so the big Job
  ;; waits for a session to be stopped, and the small one behind it, which fits, is admitted.
  (let [gib  (* 1024 1024 1024)
        dir  (fs/create-temp-dir {:prefix "nido-dispatch-gate"})
        ws   (assoc d/empty-state :identity {:project :p :created-at "2026-12-10T00:00:00Z"})
        own  {:kind :workstream :id "p/ws-1"}
        s    (-> ws (client-job "big" :test-suite own 100 200) (client-job "small" :review-judge own 110 100))
        s    (assoc-in s [:jobs "big" :machine :requests 0 :kind] :big)
        port (#'nido.core.release/machine-port (constantly nil))
        free (atom (+ (* 6 gib) @#'nido.platform.admission/headroom-bytes))]
    (try
      (with-redefs-fn {#'nido.platform.admission/*root*            (constantly dir)
                       #'nido.platform.admission/*log-root*        (constantly (fs/path dir "log"))
                       #'nido.platform.admission/*read-host*       (fn [] {:available-bytes @free :pressure 0.0 :load 0.0
                                                                           :cores 14 :processes []})
                       #'nido.platform.admission/*read-cost-table* (constantly {:big {:peak-bytes (* 8 gib)}
                                                                                :agent-run {:peak-bytes gib}})}
        (fn []
          (let [cmds #(into {} (map (juxt (comp :job :command) (comp :command :command)))
                            (remove nil? (#'b/dispatch {"p/ws-1" {:state s}} 200 (:hold! port))))]
            (is (= {"big" :starve-job "small" :admit-job} (cmds)))
            (testing "a session stopped, it fits and goes first"
              (reset! free (* 64 gib))
              (is (= {"big" :admit-job "small" :admit-job} (cmds)))))
          ((:sync! port) {})))
      (finally
        (doseq [id (keys @@#'nido.platform.admission/locks)] (#'nido.platform.admission/drop-lock! id))
        (reset! @#'nido.platform.admission/held {})
        (fs/delete-tree dir)))))

(deftest a-job-requesting-no-cpu-is-not-held-behind-a-refused-one
  (let [ws  (assoc d/empty-state :identity {:project :p :created-at "2026-12-10T00:00:00Z"})
        own {:kind :workstream :id "p/ws-1"}
        s   (-> ws (client-job "big" :test-suite own 100 1300) (client-job "old" :review own 110))
        ;; a Job committed before Jobs requested CPU: memory alone
        s   (assoc-in s [:jobs "old" :machine :requests] [d/memory-request])
        asked (atom [])]
    (#'b/dispatch {"p/ws-1" {:state s}} 200 (fn [k _] (swap! asked conj k) (not= k "p/ws-1/big/1")))
    (is (= ["p/ws-1/big/1" "p/ws-1/old/1"] @asked))))

(deftest the-queues-name-the-cpu-each-job-requests
  (let [ws (assoc d/empty-state :identity {:project :p :created-at "2026-12-10T00:00:00Z"})
        own {:kind :workstream :id "p/ws-1"}
        s  (-> ws (client-job "a" :fukan-check own 100) (step! {:command :admit-job :job "a" :now 110})
               (client-job "b" :test-suite own 120 900))
        cpu (some #(when (= "cpu" (:resource %)) %) (b/queues {"p/ws-1" {:state s}} 200))]
    (is (:machine-scope? cpu) "the machine's gate counts it")
    (is (= [["a" 200]] (mapv (juxt :job :amount) (:holders cpu))))
    (is (= [["b" 900]] (mapv (juxt :job :amount) (:waiting cpu))))))

(deftest a-fire-whose-admission-is-given-back-keeps-its-trigger-s-unit
  ;; [max-in-flight-at-dispatch]: a unit is held from its first Job's admission until the
  ;; UnitOfWork ends, released only while its Job is Held. A Job whose admission is given back
  ;; before its Attempt began was never Held, so a younger fire is not admitted in its place.
  (let [a  (fire "a" 100 in-flight-1)
        j  (key (first (:jobs a)))
        a  (-> a (step! {:command :admit-job :job j :now 100})
               (step! {:command :unadmit-job :job j :now 130}))
        states {"work:p/a" {:state a} "work:p/b" {:state (fire "b" 200 in-flight-1)}}
        ds (remove nil? (#'b/dispatch states 300 (constantly true)))]
    (is (= :starved (job-state states "work:p/a")))
    (is (= [["work:p/a" :admit-job]] (mapv (juxt :ws (comp :command :command)) (filter #(= :admit-job (get-in % [:command :command])) ds)))
        "the given-back fire is admitted again on the unit it holds; the younger one waits")
    (is (not-any? #(and (= "work:p/b" (:ws %)) (= :admit-job (get-in % [:command :command]))) ds))))

(deftest an-admission-given-back-before-its-record-waits-again-and-spends-no-budget
  ;; [waiting-spends-no-wall-clock-turn] [order-is-class-then-arrival]: a Job admitted, whose
  ;; Attempt's record the machine's gate refused (a lost lease it could not take back at once),
  ;; gives its admission back: Starved again, its budget stopped, its Attempt not begun — and the
  ;; dispatcher asks the gate for it again on its timer, in the gate's order.
  (let [s  (fire "a" 100 {:budget "1s"})
        j  (key (first (:jobs s)))
        s1 (step! s {:command :admit-job :job j :now 100})
        s2 (step! s1 {:command :unadmit-job :job j :now 130})
        t2 (get-in s2 [:jobs j])]
    (is (d/attempt-awaited? (get-in s1 [:jobs j])) "admitted, its Attempt is the runner's to start")
    (is (= :starved (get-in t2 [:machine :state])))
    (is (not (d/attempt-awaited? t2)) "given back, no runner starts it")
    (is (= :running (:status t2)) "the Job itself still stands")
    (is (= :working (:kind (d/activity s1))) "admitted, its run is working")
    (is (= {:kind :waiting-memory :job j :unit (:unit t2)} (d/activity s2))
        "given back, its run reads as waiting, not working")
    (is (#'b/memory-waiting? {"work:p/a" {:state s2}}) "it waits on the gate, asked again on a timer")
    (is (empty? (remove nil? (#'b/dispatch {"work:p/a" {:state s2}} 1000000 (constantly false))))
        "while the gate refuses it, nothing expires: its wait spends none of its budget")
    (let [keys-held (atom [])
          out (remove nil? (#'b/dispatch {"work:p/a" {:state s2}} 5000
                                         (fn [k _] (swap! keys-held conj k) true)))]
      (is (= [(str "work:p/a/" j "/1")] @keys-held)
          "asked for under the key it was first admitted by, where the gate keeps its place")
      (is (some #(and (= :admit-job (get-in % [:command :command]))
                      (str/includes? (:key %) "/g1@"))
                out)
          "its admission is a new command, never answered by the one that admitted it before"))
    (let [s3 (step! s2 {:command :admit-job :job j :now 5000})]
      (is (d/attempt-awaited? (get-in s3 [:jobs j])) "admitted anew, the same Attempt starts")
      (is (= 1 (:attempt (get-in s3 [:jobs j])))))
    (testing "refused once its record is committed, or while it is not admitted"
      (let [[_ _ r] (d/step s2 {:command :unadmit-job :job j :now 140})]
        (is (= :job-not-admitted (:reason r))))
      (let [rec (step! s1 {:command :record-attempt :job j :attempt 1 :enclosure "e" :bound {:session "s"} :now 120})
            [_ _ r] (d/step rec {:command :unadmit-job :job j :now 130})]
        (is (= :attempt-already-recorded (:reason r)))))))

(deftest an-admission-refused-under-an-unknown-is-asked-for-again-once-it-settles
  ;; [unknowns-settled-admit-again] an unknown recorded after the dispatcher asked commits a
  ;; refusal under the admission's key; once it settles, the admission is asked for under a new key
  (let [ws     "p/w"
        st     (reduce step! d/empty-state
                       (sessions/expand [{:command :open-unit :unit "u" :project "p" :goal "g" :session-cwd "/w"}
                                         {:command :start-job :job "t" :unit "u" :spec spec :now 100}]))
        states {ws {:state st}}
        [d1]   (remove nil? (#'b/dispatch states 200 (constantly true)))
        s1     (update-in states [ws :state] step! {:command :record-unknown :unit "u" :key "lost"})
        [_ _ refused] (d/step (get-in s1 [ws :state]) (assoc (:command d1) :now 200))
        s2     (update-in s1 [ws :state] step! {:command :settle-unknown :unit "u" :key "lost" :how :observed})
        [d2]   (remove nil? (#'b/dispatch s2 300 (constantly true)))]
    (is (= :admit-job (get-in d1 [:command :command])))
    (is (= :unit-has-unknowns (:reason refused)) "refused while the unknown stood")
    (is (= :admit-job (get-in d2 [:command :command])) "asked for again once it settled")
    (is (not= (:key d1) (:key d2)) "under a key the refusal does not answer")))
