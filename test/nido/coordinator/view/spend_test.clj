(ns nido.coordinator.view.spend-test
  (:require
   [clojure.java.io]
   [clojure.test :refer [deftest is testing]]
   [clojure.walk]
   [babashka.fs]
   [malli.core :as m]
   [nido.coordinator.record.records]
   [nido.coordinator.record.session-events]
   [nido.coordinator.record.turns]
   [nido.coordinator.record.workstream]
   [nido.metrology.sample]
   [nido.metrology.store]
   [nido.platform.project]
   [nido.coordinator.view.spend :as spend]))

(def ^:private min 60000)
(def ^:private t0 1800000000000) ; on a minute boundary

(defn- at [n] (+ t0 (* n min)))

(defn- conv
  "An agent conversation whose counters read `pts` ([minute input busy-ms] …) at those passes."
  [id pts & {:as more}]
  (merge {:kind :conversation :unit (str "agent/claude/" id) :provider :claude :conversation id
          :first-message-at (+ (at 0) 1000) :before nil
          :points (mapv (fn [[n in busy]] {:at (at n) :tokens {[:input "m"] in} :busy-ms busy}) pts)}
         more))

(defn- input [& {:as more}]
  (merge {:window {:from t0 :to (at 10) :tier :raw}
          :since (- t0 (* 60 min))
          :passes (mapv at (range -1 10))
          :conversations [] :turns [] :loops [] :launches [] :sessions [] :ledgers {}
          :unreadable []}
         more))

(defn- tokens-of [m pred] (get-in (some #(when (pred %) %) (:conversations m)) [:tokens [:input "m"]]))

;; ── owner-of, for each kind of conversation ─────────────────────────────────

(def ^:private facts
  {:turns    {"c-cond" {:project "nido" :ws "ws-1" :turn "t1" :unit nil}
              "c-seat" {:project "nido" :ws "ws-1" :turn "t2" :unit "u1"}}
   :launches {"c-judge" {:loop "L1" :launch "x1" :role :review-judge}}
   :loops    {"L1" {:loop "L1" :project "nido" :ws "ws-2" :kind :design}}
   :sessions {"c-person" {:conversation "c-person" :cwd "/w"
                          :owner {:kind :session :project "nido" :ws "ws-3" :session "s"}}
              "c-op"     {:conversation "c-op" :cwd "/h/operator" :owner {:kind :operator :clutch "mothership"}}
              "c-else"   {:conversation "c-else" :cwd "/tmp" :owner {:kind :none}}}
   :parents  {"c-seat" {:role :seat :project "nido" :ws "ws-1" :turn "t2"}
              "c-op"   {:role :operator :clutch "mothership"}
              "c-none" {:role :unattributed :why "x"}}})

(defn- owner [c] (spend/owner-of c facts))

(deftest owner-of-joins-each-kind-of-conversation-by-the-record-that-names-it
  (is (= {:role :conductor :project "nido" :ws "ws-1" :turn "t1"} (owner {:kind :conversation :conversation "c-cond"})))
  (is (= {:role :seat :project "nido" :ws "ws-1" :turn "t2"} (owner {:kind :conversation :conversation "c-seat"})))
  (is (= {:role :review-judge :project "nido" :ws "ws-2" :loop "L1" :launch "x1"}
         (owner {:kind :conversation :conversation "c-judge"})))
  (is (= {:role :person :project "nido" :ws "ws-3" :session "s"} (owner {:kind :conversation :conversation "c-person"})))
  (is (= {:role :operator :clutch "mothership"} (owner {:kind :conversation :conversation "c-op"}))
      "the operator carries its clutch and no project or workstream")
  (testing "a subagent takes its parent's workstream as a specialist"
    (is (= {:role :specialist :project "nido" :ws "ws-1" :parent "c-seat" :agent-type "Explore"}
           (owner {:kind :subagent :conversation "c-seat/a1" :parent "c-seat" :agent-type "Explore"}))))
  (testing "a subagent of the operator's or an unattributed parent takes that owner as it stands"
    (is (= {:role :operator :clutch "mothership"}
           (owner {:kind :subagent :conversation "c-op/a1" :parent "c-op" :agent-type "Explore"})))
    (is (= :unattributed (:role (owner {:kind :subagent :conversation "c-none/a" :parent "c-none" :agent-type "x"})))))
  (testing "anything else is unattributed, saying why"
    (is (= :unattributed (:role (owner {:kind :conversation :conversation "c-else"}))))
    (is (string? (:why (owner {:kind :conversation :conversation "nobody"})))))
  (testing "a turn's record wins over a session that ran in the same place"
    (is (= :seat (:role (spend/owner-of {:kind :conversation :conversation "c-seat"}
                                        (assoc-in facts [:sessions "c-seat"] (get-in facts [:sessions "c-person"]))))))))

(deftest operator-spend-is-the-clutch-s-total-and-no-workstream-s
  (let [m (spend/model (input :conversations [(conv "c-op" [[1 100 0] [2 150 0]])]
                              :sessions [{:conversation "c-op" :cwd "/h/operator"
                                          :owner {:kind :operator :clutch "mothership"}
                                          :prompts [] :stops []}]))]
    (is (= 150 (get-in m [:operator :tokens [:input "m"]])) "placed whole: it began after the pass before its first point")
    (is (empty? (:workstreams m)))
    (is (= 1 (count (:conversations m))) "and it keeps a row of its own")
    (is (= (+ (at 0) 1000) (:started-at (first (:conversations m)))))))

;; ── placement ────────────────────────────────────────────────────────────────

(deftest a-conversation-is-counted-from-the-pass-before-its-first-point
  (testing "one begun after the previous pass is placed whole"
    (is (= 50 (tokens-of (spend/model (input :conversations [(conv "a" [[3 50 0]] :first-message-at (at 2.5))])) some?))))
  (testing "one under way before the first :agents pass keeps its earlier spend out of every window"
    (let [m (spend/model (input :since (at 3) :passes (mapv at (range 3 10))
                                :conversations [(conv "b" [[3 1000 0] [4 1040 0]] :first-message-at (at -500))]))]
      (is (= {:value 40 :partial (str "the agent series began at " (java.time.Instant/ofEpochMilli (at 3))
                                      "; spend before it is in no figure")}
             (tokens-of m some?)))))
  (testing "a conversation with a point before the window is measured from it"
    (is (= 30 (tokens-of (spend/model (input :conversations [(conv "c" [[5 130 0]] :first-message-at (at -90)
                                                                    :before {:at (at -5) :tokens {[:input "m"] 100} :busy-ms 0})]))
                         some?)))))

(deftest a-message-repeated-in-the-store-is-not-counted-twice-by-the-model
  (is (= 70 (tokens-of (spend/model (input :conversations [(conv "a" [[1 70 0] [2 70 0] [3 70 0]])])) some?))
      "a counter that does not move between passes adds nothing"))

;; ── figures say what they lack ───────────────────────────────────────────────

(deftest a-figure-before-the-series-began-is-unavailable-never-zero
  (let [m (spend/model (input :since nil :conversations []))]
    (is (= {:unavailable "no :agents pass has run on this machine; the agent series have not begun"}
           (get-in m [:operator :tokens [:input "*"]]))))
  (let [m (spend/model (input :since (at 20) :conversations []))]
    (is (re-find #"after this span" (get-in m [:unattributed :tokens [:output "*"] :unavailable])))))

(deftest unreadable-records-make-joined-figures-unavailable-saying-which
  (let [m (spend/model (input :conversations [(conv "a" [[1 70 0]])]
                              :unreadable [{:source "turns" :why "core unreachable"}]))]
    (is (= 70 (tokens-of m some?)) "a conversation's own tokens are the store's")
    (is (re-find #"turns \(core unreachable\)" (get-in m [:unattributed :tokens [:input "*"] :unavailable])))))

;; ── stages ───────────────────────────────────────────────────────────────────

(deftest spend-takes-the-stage-of-the-newest-ledger-entry-at-or-before-it
  (let [kinds [[0 :intent] [1 :baseline] [2 :design] [3 :design-cleared] [4 :review] [5 :qa-plan] [6 :merged]]
        ledger (mapv (fn [[n k]] {:seq (inc n) :kind k :at (+ (at n) 1)}) kinds)
        ;; one spend in each minute, after that minute's entry
        c (conv "s" (vec (for [n (range 0 7)] [n (* 10 (inc n)) 0])) :first-message-at (at -1))
        m (spend/model (input :window {:from t0 :to (at 10) :tier :raw}
                              :conversations [c]
                              :turns [{:project "nido" :ws "ws-1" :turn "t" :unit "u" :conversation "s"
                                       :status :done :runs []}]
                              :ledgers {"nido/ws-1" ledger}))
        by (:by-stage (first (:workstreams m)))]
    (is (= {:intent 10 :survey 10 :design 10 :build 10 :review 10 :qa 10}
           (update-vals (dissoc by :landing) #(get % [:input "m"]))))
    (testing "a spend before the first entry is :intent"
      (is (= 10 (get-in by [:intent [:input "m"]]))))))

(deftest a-loop-launch-s-spend-is-its-loop-s-stage
  (let [m (spend/model (input :conversations [(conv "j" [[1 10 0]])]
                              :loops [{:project "nido" :ws "ws-1" :loop "L" :kind :baseline :started-at t0
                                       :ended-at nil :status nil}]
                              :launches [{:loop "L" :launch "x" :conversation "j" :stage :judge :round 1
                                          :attempt :first :role :review-judge :started-at t0 :ended-at nil
                                          :outcome :running}]
                              :ledgers {"nido/ws-1" [{:seq 1 :kind :design-cleared :at (- t0 1)}]}))]
    (is (= {:survey {[:input "m"] 10}} (:by-stage (first (:workstreams m))))
        "a baseline loop's spend is :survey whatever the ledger says")))

;; ── wall clock ───────────────────────────────────────────────────────────────

(deftest the-wall-clock-split-sums-to-the-span
  (let [ledger [{:seq 1 :kind :intent :at (at 0)}
                {:seq 2 :kind :blocker :at (at 4) :answered-at (at 6)}]
        c (conv "w" [[1 10 1000] [2 20 2000] [3 20 2000] [5 30 3000] [7 30 3000]])
        m (spend/model (input :conversations [c]
                              :turns [{:project "nido" :ws "ws-1" :turn "t" :unit nil :conversation "w"
                                       :status :done :runs []}]
                              :ledgers {"nido/ws-1" ledger}))
        {:keys [span working waiting neither admission]} (:wall-clock (first (:workstreams m)))]
    (is (= (* 10 min) span))
    (is (= (* 3 min) working) "the minutes its busy time rose: 1, 2 and 5")
    (is (= (* 1 min) waiting) "the blocker's minutes 4 and 5, less the working minute 5")
    (is (= (+ working waiting neither) span))
    (is (= {:unavailable "nido keeps no record of when a wait for memory ended"} admission))))

;; ── waste, trends, comparisons ───────────────────────────────────────────────

(deftest waste-names-later-rounds-relaunches-stand-ins-and-failed-turns
  (let [launch (fn [id conv round attempt] {:loop "L" :launch id :conversation conv :stage :judge :round round
                                           :attempt attempt :role :review-judge :started-at t0
                                           :ended-at (at 1) :outcome :answered})
        m (spend/model (input :conversations [(conv "a" [[1 10 0]]) (conv "b" [[1 20 0]])
                                              (conv "c" [[1 30 0]]) (conv "d" [[1 40 0]])]
                              :loops [{:project "nido" :ws "ws-1" :loop "L" :kind :diff :started-at t0
                                       :ended-at nil :status nil}]
                              :launches [(launch "x1" "a" 1 :first) (launch "x2" "b" 2 :first)
                                         (launch "x3" "c" 1 :stand-in)]
                              :turns [{:project "nido" :ws "ws-1" :turn "t" :unit "u" :conversation "d"
                                       :status :failed :runs [{:launched-at t0 :last-write-at (at 2) :asked? false}]}]
                              :ledgers {"nido/ws-1" [{:seq 1 :kind :intent :at t0}]}))
        w (:waste (first (:workstreams m)))]
    (is (= #{[:later-round "x2" 20] [:stand-in "x3" 30] [:failed-turn "t" 40]}
           (set (map (fn [x] [(:why x) (:ref x) (get-in x [:tokens [:input "m"]])]) w))))
    (is (= (* 2 min) (:wall-ms (some #(when (= "t" (:ref %)) %) w))))))

(deftest daily-totals-and-comparisons-carry-the-same-figures-on-both-sides
  (let [turn (fn [ws c] {:project "nido" :ws ws :turn (str "t-" ws) :unit nil :conversation c :status :done :runs []})
        m (spend/model (input :conversations [(conv "a" [[1 10 0]]) (conv "b" [[2 25 0]] :first-message-at (at 1.5))]
                              :turns [(turn "ws-1" "a") (turn "ws-2" "b")]
                              :ledgers {"nido/ws-1" [{:seq 1 :kind :intent :at t0}]
                                        "nido/ws-2" [{:seq 1 :kind :intent :at t0}]}
                              :compare {:workstreams ["ws-1" "ws-2"]}))]
    (is (= [{:project "nido" :day "2027-01-15" :tokens {[:input "m"] 35} :working-ms 0}] (:days m)))
    (is (= [10 25] (map #(get-in % [:tokens [:input "m"]]) (get-in m [:compare :sides]))))
    (is (apply = (map #(set (keys %)) (get-in m [:compare :sides])))))
  (let [m (spend/model (input :conversations [(conv "a" [[1 10 0] [6 30 0]])]
                              :compare {:ranges [{:from t0 :to (at 5)} {:from (at 5) :to (at 10)}]}))]
    (is (= [10 20] (map #(get-in % [:tokens [:input "m"]]) (get-in m [:compare :sides]))))))

;; ── the shapes the design declares ───────────────────────────────────────────

(def ^:private declared
  "The Kinds canvas/coordinator/view/spend.clj declares, as a malli registry: each Kind's schema
   with every other Kind it names made a reference."
  (let [forms (with-open [r (java.io.PushbackReader. (clojure.java.io/reader "canvas/coordinator/view/spend.clj"))]
                (doall (take-while some? (repeatedly #(read {:eof nil} r)))))
        kinds (into {} (keep (fn [f] (when (and (seq? f) (= 'Kind (first f))) [(second f) (last f)]))) forms)
        ref   (fn [x] (if (and (symbol? x) (contains? kinds x)) (keyword "spend" (name x)) x))]
    (into {} (map (fn [[k v]] [(keyword "spend" (name k)) (clojure.walk/postwalk ref v)])) kinds)))

(def ^:private registry {:registry (merge (m/default-schemas) declared)})

(defn- valid? [kind x]
  (m/validate (m/schema (keyword "spend" kind) registry) x))

(deftest the-model-and-its-owners-validate-as-the-design-declares-them
  (let [in (input :conversations [(conv "a" [[1 10 1000] [2 20 2000]]) (conv "op" [[1 5 0]])
                                  (assoc (conv "a/x" [[2 7 0]]) :kind :subagent :unit "agent/claude/a/Explore/x"
                                         :parent "a" :agent-type "Explore" :agent-id "x")]
                  :turns [{:project "nido" :ws "ws-1" :turn "t" :unit "u" :conversation "a" :status :failed
                           :runs [{:launched-at t0 :last-write-at (at 2) :asked? true}]}]
                  :sessions [{:conversation "op" :cwd "/h/operator" :owner {:kind :operator :clutch "c"}
                              :prompts [t0] :stops [(at 1)]}]
                  :ledgers {"nido/ws-1" [{:seq 1 :kind :intent :at t0} {:seq 2 :kind :blocker :at (at 3) :answered-at nil}]}
                  :compare {:ranges [{:from t0 :to (at 5)} {:from (at 5) :to (at 10)}]})]
    (is (valid? "SpendInput" in) "the fixture is a SpendInput")
    (let [m (spend/model in)]
      (is (valid? "SpendModel" m) (pr-str (:errors (m/explain (m/schema :spend/SpendModel registry) m))))
      (is (every? #(valid? "SpendOwner" (:owner %)) (:conversations m))))
    (is (valid? "SpendModel" (spend/model (input :since nil :compare {:workstreams ["a" "b"]}))))))

;; ── gather ───────────────────────────────────────────────────────────────────

(deftest gather-answers-what-it-read-parsed-and-lists-what-it-could-not
  (let [root  (str (babashka.fs/create-temp-dir))
        sroot (str (babashka.fs/path root "metrology"))
        roots {:claude "test/fixtures/metrology/agents/claude" :codex "test/fixtures/metrology/agents/codex"}
        now   (System/currentTimeMillis)
        t1    (- now (* 5 min))
        t2    (- now (* 4 min))]
    (doseq [t [t1 t2]]
      (nido.metrology.store/append! sroot {:kind :agents :at t :covered #{}
                                           :points (nido.metrology.sample/agent-points roots nil t)}))
    (with-redefs [nido.metrology.store/agent-store-root (constantly sroot)
                  nido.platform.project/list-projects (constantly {:nido {}})
                  nido.coordinator.record.turns/turns (fn [& _] (throw (ex-info "core unreachable" {})))
                  nido.coordinator.record.records/loops (constantly {})
                  nido.coordinator.record.workstream/session-places (constantly [])
                  nido.coordinator.record.session-events/conversations (fn [& _] [])
                  nido.coordinator.record.session-events/chat-conversations (constantly [])]
      (let [in (spend/gather root now {:from (- now (* 10 min)) :to now})]
        (is (valid? "SpendInput" in) (pr-str (:errors (m/explain (m/schema :spend/SpendInput registry) in))))
        (is (seq (:conversations in)) "every conversation of the fixture logs")
        (is (some #(= :subagent (:kind %)) (:conversations in)))
        (is (= [t1 t2] (:passes in)))
        (is (= t1 (:since in)) "the series began at the store's first :agents pass")
        (is (= [{:source "turns" :why "core unreachable"}] (:unreadable in))
            "a source that could not be read is listed, never read as empty")
        (testing "and the model of it validates"
          (is (valid? "SpendModel" (spend/model in))))))))
