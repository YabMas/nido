(ns nido.coordinator.view.spend-test
  (:require
   [clojure.java.io]
   [clojure.test :refer [deftest is testing]]
   [clojure.walk]
   [malli.core :as m]
   [nido.coordinator.record.accounting :as accounting]
   [nido.coordinator.view.spend :as spend]))

(def ^:private min 60000)
(def ^:private day 86400000)
(def ^:private t0 1800000000000)

(defn- at [n] (+ t0 (* n min)))

;; ── row facts, as record-accounting answers them ─────────────────────────────

(defn- job-fact
  "A Job's row fact recorded on stream `ws`: `opts` overrides any field of the row, and :ended-at
   and :loop-status the fact's own."
  [ws job type & {:keys [ended-at loop-status] :as opts}]
  (cond-> {:ws ws :ended-at (or ended-at (at 5))
           :row (merge {:job job :type type :owners [{:kind :workstream :id ws}]
                        :conversations {} :outcome :succeeded :requests []
                        :queue-ms 0 :starved-ms 0 :held-ms 0 :running-ms 0 :attempts 1
                        :tokens {} :usage {}}
                       (dissoc opts :ended-at :loop-status))}
    loop-status (assoc :loop-status loop-status)))

(defn- conv [id n] {id {"m" {:input n}}})

(defn- session-fact [ws session & {:as opts}]
  {:ws (str "session:nido/" session) :ended-at (at 5)
   :row (merge {:session session :type :session
                :owners (cond-> [{:kind :session :id (str "session:nido/" session)}]
                          ws (conj {:kind :workstream :id ws}))
                :conversations {} :outcome :succeeded :requests []
                :queue-ms 0 :starved-ms 0 :held-ms 0 :running-ms 0 :attempts 0 :tokens {} :usage {}}
               opts)})

(defn- operator-fact [clutch conversations]
  {:ws "operator:clutch" :ended-at (at 5)
   :row {:operator clutch :day "2027-01-15" :type :operator :owners [{:kind :operator :id clutch}]
         :conversations conversations :usage {}}})

(defn- run-fact [uow trigger job conversations]
  (job-fact (str "work:nido/" uow) job :agent
            :owners [{:kind :unit-of-work :id (str "work:nido/" uow)}]
            :trigger trigger :conversations conversations))

(defn- input [& {:as more}]
  (merge {:window {:from t0 :to (at 10)} :rows [] :unreadable []} more))

(defn- in [toks] (get toks [:input "m"]))

;; ── owner-of, for each kind of row ───────────────────────────────────────────

(deftest owner-of-reads-each-role-off-the-row-alone
  (is (= {:role :conductor :project "nido" :ws "ws-1" :job "d1"}
         (spend/owner-of (job-fact "nido/ws-1" "d1" :dispose))))
  (is (= {:role :seat :project "nido" :ws "ws-1" :job "a1"}
         (spend/owner-of (job-fact "nido/ws-1" "a1" :agent
                                   :owners [{:kind :unit-of-work :id "u1"} {:kind :workstream :id "nido/ws-1"}]))))
  (doseq [r [:review-judge :review-amender :review-warden :review-fixer]]
    (is (= {:role r :project "nido" :ws "ws-2" :loop "L1" :job "j"}
           (spend/owner-of (job-fact "nido/ws-2" "j" r :review {:loop "L1" :round 1 :role r :attempt :first})))))
  (is (= {:role :person :project "nido" :ws "ws-3" :session "s1"}
         (spend/owner-of (session-fact "nido/ws-3" "s1"))))
  (is (= {:role :run :project "nido" :unit-of-work "u9" :trigger "sweep"}
         (spend/owner-of (run-fact "u9" "sweep" "r1" {})))
      "a run carries its project, UnitOfWork and trigger, and no workstream")
  (is (= {:role :operator :clutch "mothership"} (spend/owner-of (operator-fact "mothership" {})))
      "the operator carries its clutch and no project or workstream")
  (testing "every other row is unattributed, saying why"
    (is (= :unattributed (:role (spend/owner-of (session-fact nil "s2")))) "a Session no workstream owns")
    (is (= :unattributed (:role (spend/owner-of (job-fact "nido/ws-1" "t" :test-suite)))))
    (is (= :unattributed (:role (spend/owner-of (job-fact "loop:nido/L1" "j" :review-judge :owners [{:kind :job :id "x"}]
                                                          :review {:loop "L1" :round 1 :role :review-judge :attempt :first}))))
        "a review loop's Job that names no workstream")
    (is (= :unattributed (:role (spend/owner-of (job-fact "work:nido/u1" "j" :agent
                                                          :owners [{:kind :unit-of-work :id "work:nido/u1"}])))))
    (is (string? (:why (spend/owner-of (job-fact "nido/ws-1" "t" :command)))))))

;; ── totals ───────────────────────────────────────────────────────────────────

(deftest every-conversation-a-row-names-is-totalled-under-its-owner
  (let [m (spend/model (input :rows [(job-fact "nido/ws-1" "d1" :dispose :conversations (conv "c1" 10))
                                     (job-fact "nido/ws-1" "d2" :dispose :conversations (conv "c1" 5))
                                     (job-fact "nido/ws-1" "a1" :agent :conversations (merge (conv "c2" 7) (conv "c3" 1)))]))]
    (is (= {["c1" "d1"] 10 ["c1" "d2"] 5 ["c2" "a1"] 7 ["c3" "a1"] 1}
           (into {} (map (fn [c] [[(:conversation c) (get-in c [:owner :job])] (in (:tokens c))])) (:conversations m))))
    (let [w (first (:workstreams m))]
      (is (= 23 (in (:tokens w))))
      (is (= {"c1" 15 "c2" 7 "c3" 1} (update-vals (:by-conversation w) in)))
      (is (= {:conductor 15 :seat 8} (update-vals (:by-role w) in)))
      (is (= {"d1" 10 "d2" 5 "a1" 8} (update-vals (:by-job w) in))))))

(deftest a-legacy-row-s-tokens-are-counted-though-it-names-no-conversation
  (let [m (spend/model (input :rows [(job-fact "nido/ws-1" "d1" :dispose :tokens {"m" {:input 40 :output 2}})]))
        w (first (:workstreams m))]
    (is (= {[:input "m"] 40 [:output "m"] 2} (:tokens w)))
    (is (= [] (:conversations m)))))

(deftest operator-run-and-unattributed-spend-each-have-a-total-of-their-own
  (let [m (spend/model (input :rows [(operator-fact "mothership" (merge (conv "o1" 3) (conv "o2" 4)))
                                     (run-fact "u9" "sweep" "r1" (conv "rc" 6))
                                     (run-fact "u9" "sweep" "r2" (conv "rc2" 1))
                                     (job-fact "nido/ws-1" "c" :agent-call :conversations (conv "x" 9))
                                     (job-fact "nido/ws-1" "d1" :dispose :conversations (conv "d" 2))]))]
    (is (= 7 (in (get-in m [:operator :tokens]))))
    (is (= [{:project "nido" :unit-of-work "u9" :trigger "sweep" :tokens {[:input "m"] 7}}] (:runs m)))
    (is (= 9 (in (get-in m [:unattributed :tokens]))))
    (testing "none of them is in a workstream's figures"
      (is (= ["ws-1"] (map :ws (:workstreams m))))
      (is (= 2 (in (:tokens (first (:workstreams m))))))
      (is (= #{:conductor} (set (keys (:by-role (first (:workstreams m))))))))
    (testing "a run's spend is in its project's day, the operator's in none"
      (is (= [{:project "nido" :day (#'spend/day-of (at 5)) :tokens {[:input "m"] 9} :running-ms 0}]
             (:days m))))))

(deftest a-session-whose-transcripts-did-not-read-is-listed-and-blocks-no-figure
  (let [row (session-fact "nido/ws-1" "s" :conversations (conv "c" 3) :unread "broken")
        m   (spend/model (input :rows [row]))]
    (is (= [{:source "accounting row s" :why "broken"}] (:unreadable m)))
    (is (= 3 (in (:tokens (first (:workstreams m))))))))

(deftest a-row-s-stage-is-the-one-it-names
  (let [w (first (:workstreams (spend/model (input :rows [(job-fact "nido/ws-1" "a" :agent :stage :implement :conversations (conv "a" 3))
                                                          (job-fact "nido/ws-1" "d" :dispose :conversations (conv "d" 4))]))))]
    (is (= {:implement 3 :unattributed 4} (update-vals (:by-stage w) in)))))

(deftest a-workstream-s-wall-clock-is-its-rows-summed
  (let [w (first (:workstreams (spend/model
                                (input :rows [(job-fact "nido/ws-1" "a" :agent :running-ms 100 :held-ms 10 :queue-ms 5 :starved-ms 2)
                                              (job-fact "nido/ws-1" "t" :test-suite :running-ms 50 :queue-ms 7)
                                              (session-fact "nido/ws-1" "s" :running-ms 1000)]))))]
    (is (= {:running 1150 :held 10 :queued 12 :starved 2} (:wall-clock w))
        "an unattributed row of the workstream is its time too")))

;; ── waste ────────────────────────────────────────────────────────────────────

(deftest waste-names-later-rounds-timed-out-loops-relaunches-stand-ins-and-failed-jobs
  (let [rv (fn [round attempt] {:loop "L" :round round :role :review-judge :attempt attempt})
        m  (spend/model
            (input :rows [(job-fact "nido/ws-1" "r1" :review-judge :review (rv 1 :first) :conversations (conv "a" 1))
                          (job-fact "nido/ws-1" "r2" :review-judge :review (rv 2 :first) :conversations (conv "b" 2) :running-ms 30)
                          (job-fact "nido/ws-1" "r3" :review-judge :review (rv 1 :relaunch))
                          (job-fact "nido/ws-1" "r4" :review-judge :review (rv 1 :stand-in))
                          (job-fact "nido/ws-1" "r5" :review-judge :review (rv 1 :first) :loop-status :timed-out)
                          (job-fact "nido/ws-1" "f" :agent :outcome :failed)
                          (job-fact "nido/ws-1" "x" :agent :outcome :cancelled)
                          (job-fact "nido/ws-1" "ok" :agent)]))
        ws (:waste (first (:workstreams m)))]
    (is (= {"r2" :later-round "r3" :relaunch "r4" :stand-in "r5" :timed-out-loop "f" :failed-job "x" :cancelled-job}
           (into {} (map (juxt :job :why)) ws)))
    (is (= {:job "r2" :why :later-round :tokens {[:input "m"] 2} :running-ms 30}
           (some #(when (= "r2" (:job %)) %) ws)))))

(deftest an-unattributed-row-s-tokens-are-in-no-workstream-s-waste
  (let [m (spend/model (input :rows [(job-fact "nido/ws-1" "c" :agent-call :outcome :failed :running-ms 40 :conversations (conv "x" 9))
                                     (job-fact "nido/ws-1" "f" :agent :outcome :failed :conversations (conv "y" 2))]
                              :compare {:workstreams ["ws-1" "ws-2"]}))
        by (into {} (map (juxt :job identity)) (:waste (first (:workstreams m))))]
    (is (= 9 (in (get-in m [:unattributed :tokens]))))
    (is (= {:job "c" :why :failed-job :tokens {} :running-ms 40} (by "c")) "its Job and time are still named")
    (is (= 2 (in (:tokens (by "f")))))
    (is (= 2 (in (get-in m [:compare :sides 0 :waste-tokens])) (in (get-in m [:compare :sides 0 :tokens])))
        "wasted tokens are among the workstream's own")))

;; ── unreadable rows ──────────────────────────────────────────────────────────

(deftest unreadable-rows-make-every-figure-unavailable-never-zero
  (let [why "the core did not answer: down"
        m   (spend/model (input :unreadable [{:source "accounting" :why why}]
                                :compare {:workstreams ["ws-1" "ws-2"]}))]
    (is (every? :unavailable (vals (get-in m [:operator :tokens]))))
    (is (every? :unavailable (vals (get-in m [:unattributed :tokens]))))
    (is (re-find #"down" (:unavailable (get-in m [:operator :tokens [:input "*"]]))))
    (is (every? :unavailable (vals (get-in m [:compare :sides 0 :wall-clock]))))
    (is (= [] (:workstreams m)) "no workstream is listed as having spent nothing")
    (is (not (contains? m :jobs)) "no rows read, no sums claimed")
    (is (= [{:source "accounting" :why why}] (:unreadable m)))))

;; ── days and comparisons ─────────────────────────────────────────────────────

(deftest daily-totals-and-comparisons-carry-the-same-figures-on-both-sides
  (let [rows [(job-fact "nido/ws-1" "a" :agent :conversations (conv "a" 10) :running-ms 100 :ended-at (at 1))
              (job-fact "nido/ws-2" "b" :agent :conversations (conv "b" 20) :running-ms 200 :ended-at (+ (at 1) day))
              (job-fact "nido/ws-2" "c" :agent :conversations (conv "c" 5) :outcome :failed :ended-at (+ (at 2) day))]
        m    (spend/model (input :window {:from t0 :to (+ t0 (* 2 day))} :rows rows
                                 :compare {:workstreams ["ws-1" "nido/ws-2"]}))]
    (is (= [10 25] (map (comp in :tokens) (:days m))))
    (is (= [100 200] (map :running-ms (:days m))))
    (is (= [10 25] (map (comp in :tokens) (get-in m [:compare :sides]))))
    (is (= [nil 5] (map (comp in :waste-tokens) (get-in m [:compare :sides]))))
    (is (= [100 200] (map (comp :running :wall-clock) (get-in m [:compare :sides]))))
    (let [r (spend/model (input :window {:from t0 :to (+ t0 (* 2 day))} :rows rows
                                :compare {:ranges [{:from t0 :to (+ t0 day)} {:from (+ t0 day) :to (+ t0 (* 2 day))}]}))]
      (is (= [10 25] (map (comp in :tokens) (get-in r [:compare :sides])))))))

;; ── the shapes the design declares ───────────────────────────────────────────

(defn- declared-in
  "The Kinds canvas file `path` declares, as malli registry entries under namespace `prefix`: each
   Kind's schema with every other Kind it names made a reference — one of its own by `prefix`, one
   another canvas file declares by the alias it is required under (`acct/RowFact` → :acct/RowFact)."
  [path prefix]
  (let [forms (with-open [r (java.io.PushbackReader. (clojure.java.io/reader path))]
                (doall (take-while some? (repeatedly #(read {:eof nil} r)))))
        kinds (into {} (keep (fn [f] (when (and (seq? f) (= 'Kind (first f))) [(second f) (last f)]))) forms)
        ref   (fn [x] (cond (and (symbol? x) (contains? kinds x)) (keyword prefix (name x))
                            (and (symbol? x) (#{"acct" "job"} (namespace x))) (keyword (namespace x) (name x))
                            :else x))]
    (into {} (map (fn [[k v]] [(keyword prefix (name k)) (clojure.walk/postwalk ref v)])) kinds)))

(def ^:private declared
  "The Kinds canvas/coordinator/view/spend.clj declares, and those of the AccountingRow's it reads."
  (merge (declared-in "canvas/coordinator/view/spend.clj" "spend")
         (declared-in "canvas/coordinator/record/accounting.clj" "acct")
         (declared-in "canvas/core/job.clj" "job")))

(def ^:private registry {:registry (merge (m/default-schemas) declared)})

(defn- valid? [kind x]
  (m/validate (m/schema (keyword "spend" kind) registry) x))

(defn- explain [kind x] (pr-str (:errors (m/explain (m/schema (keyword "spend" kind) registry) x))))

(def ^:private every-kind-of-row
  [(job-fact "nido/ws-1" "d1" :dispose :conversations (conv "c1" 10) :stage :implement)
   (job-fact "nido/ws-1" "r2" :review-judge :review {:loop "L" :round 2 :role :review-judge :attempt :retry}
             :conversations (conv "c2" 1) :loop-status :timed-out)
   (job-fact "nido/ws-1" "t" :test-suite :outcome :failed :running-ms 9)
   (session-fact "nido/ws-1" "s1" :conversations (conv "c3" 2))
   (session-fact nil "s2")
   (run-fact "u9" "sweep" "r1" (conv "rc" 6))
   (operator-fact "mothership" (conv "o1" 3))])

(deftest the-model-and-its-owners-validate-as-the-design-declares-them
  (let [in (input :rows every-kind-of-row :compare {:ranges [{:from t0 :to (at 5)} {:from (at 5) :to (at 10)}]})]
    (is (valid? "SpendInput" in) (explain "SpendInput" in))
    (let [m (spend/model in)]
      (is (valid? "SpendModel" m) (explain "SpendModel" m))
      (is (every? #(valid? "SpendOwner" (spend/owner-of %)) every-kind-of-row))))
  (let [m (spend/model (input :unreadable [{:source "accounting" :why "x"}] :compare {:workstreams ["a" "b"]}))]
    (is (valid? "SpendModel" m) (explain "SpendModel" m))))

;; ── what the rows sum to [accounting-is-the-read] ────────────────────────────

(deftest the-jobs-rows-are-summed-per-workstream-stage-type-and-owner
  (let [rows [(job-fact "nido/ws-1" "j1" :implement :stage :implement :queue-ms 10 :running-ms 1000)
              (job-fact "nido/ws-1" "j2" :diff-review :stage :review-implementation :outcome :failed :queue-ms 30 :running-ms 3000)
              (job-fact "nido/ws-2" "j3" :implement :stage :implement :queue-ms 20 :running-ms 2000)
              (operator-fact "mothership" {})]
        sm   (spend/model (input :rows rows))
        jobs (:jobs sm)]
    (is (valid? "SpendModel" sm) (explain "SpendModel" sm))
    (is (= {"nido/ws-1" 2 "nido/ws-2" 1} (update-vals (:by-workstream jobs) :jobs)))
    (is (= 3000 (get-in jobs [:by-type :implement :running-ms])))
    (is (= {:type :implement :ended 2 :not-succeeded 0 :queue-p50 10 :queue-p95 20
            :running-p50 1000 :running-p95 2000}
           (dissoc (first (filter #(= :implement (:type %)) (get-in jobs [:flow :types]))) :per-day))
        "the dated flow snapshot: per JobType, at the median and the 95th percentile")
    (is (not-any? #(= :operator (:type %)) (get-in jobs [:flow :types])) "an operator day is no Job's flow")
    (is (= (at 10) (get-in jobs [:flow :to])) "dated by the window's end")))

;; ── gather ───────────────────────────────────────────────────────────────────

(deftest gather-reads-the-rows-and-keeps-what-a-filter-asks-for
  (let [rows [(job-fact "nido/ws-1" "a" :agent) (job-fact "nido/ws-2" "b" :agent)
              (job-fact "brian/ws-1" "c" :agent) (run-fact "u9" "sweep" "r" {})
              (operator-fact "mothership" {})]
        asked (atom nil)]
    (with-redefs [accounting/rows (fn [from to] (reset! asked [from to]) {:rows rows})]
      (let [in (spend/gather "/home" (at 100) {})]
        (is (= [(- (at 100) day) (at 100)] @asked) "the last day by default")
        (is (valid? "SpendInput" in) (explain "SpendInput" in))
        (is (= 5 (count (:rows in)))))
      (is (= ["a" "b" "r"] (map (comp :job :row) (:rows (spend/gather "/home" (at 100) {:project "nido"})))))
      (is (= ["a" "c"] (map (comp :job :row) (:rows (spend/gather "/home" (at 100) {:ws "ws-1"})))))
      (is (= ["c"] (map (comp :job :row) (:rows (spend/gather "/home" (at 100) {:ws "ws-1" :project "brian"})))))
      (is (= ["b"] (map (comp :job :row) (:rows (spend/gather "/home" (at 100) {:ws "nido/ws-2"})))))
      (is (= {:workstreams ["a" "b"]} (:compare (spend/gather "/home" (at 100) {:compare {:workstreams ["a" "b"]}})))))))

(deftest gather-lists-rows-it-could-not-read
  (with-redefs [accounting/rows (constantly {:unreadable "the core did not answer: refused"})]
    (let [in (spend/gather "/home" (at 100) {:from t0 :to (at 10)})]
      (is (= {:window {:from t0 :to (at 10)} :rows []
              :unreadable [{:source "accounting" :why "the core did not answer: refused"}]}
             in))
      (is (valid? "SpendModel" (spend/model in)))))
  (with-redefs [accounting/rows (constantly {:rows [(job-fact "nido/ws-1" "a" :agent)]
                                             :malformed [{:source "accounting row b" :why "its usage does not read"}]})]
    (let [in (spend/gather "/home" (at 100) {:ws "nido/ws-2"})]
      (is (= [{:source "accounting row b" :why "its usage does not read"}] (:unreadable in))
          "a row that did not parse is told whatever the filter: whose it was is part of what may not read")
      (is (valid? "SpendInput" in) (explain "SpendInput" in))))
  (with-redefs [accounting/rows (fn [& _] (throw (ex-info "boom" {})))]
    (is (= [{:source "accounting" :why "boom"}] (:unreadable (spend/gather "/home" (at 100) {}))))))
