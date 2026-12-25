(ns nido.core.residency-test
  "nido's vocabulary under the admission and residency it declares, over logs the core's own domain
   writes: an engine that leaves the operator's stream unread, and lets ended and idle streams leave
   memory, answers of every stream it reads what one that holds everything answers."
  (:require [clojure.test :refer [deftest is testing]]
            [nido.core.domain :as d]
            [nido.core.facts :as facts]
            [nido.core.fold :as fold]
            [nido.core.streams :as streams]
            [nido.core.vocab :as vocab]
            [nido.libraries.murmur.blob :as blob]
            [nido.libraries.murmur.engine :as engine]
            [nido.libraries.murmur.groups :as groups]
            [nido.libraries.murmur.log :as log]
            [nido.libraries.murmur.store :as store]
            [nido.libraries.murmur.vocab :as mvocab])
  (:import (java.nio.file Files)
           (java.nio.file.attribute FileAttribute)))

(def ^:private kept (:ok (mvocab/vocabulary vocab/declaration)))
(def ^:private whole (:ok (mvocab/vocabulary (dissoc vocab/declaration :admission :residency))))

;; ── the logs ─────────────────────────────────────────────────────────────────

(def ^:private spec {:executor :fake :instructions "do the thing"})
(def ^:private work-k "work:nido/u")
(def ^:private uow {:command :start-unit-of-work
                    :unit-of-work {:id "u" :project "nido" :trigger "nightly" :goal "g" :limits {:budget-ms 1000}}
                    :spec spec})
(def ^:private up {:command :record-provision-outcome :unit "u" :attempt "a" :want :up :outcome :done :cwd "/w"})
(def ^:private down {:command :record-provision-outcome :unit "u" :attempt "b" :want :destroyed :outcome :done})
(def ^:private own-job {:command :start-job :job "own" :unit "u" :spec spec})
(defn- ended [job] {:command :record-outcome :job job :attempt 1 :outcome :completed})
(defn- client-job [stream kind id]
  {:command :open-job :job id :type :review-judge :owner {:kind kind :id stream} :budget-ms 60000 :spec {}})
(defn- open-unit [u] {:command :open-unit :unit u :project "nido" :goal "g"})

(def ^:private scripts
  "What each stream's writer does, in order: every kind of stream, and every way one ends."
  {"nido/ws-1"        [(open-unit "u1") {:command :retract-unit-goal :unit "u1"} (open-unit "u2")
                       {:command :post-notice :notice "n" :text "Something happened."}]
   "nido/ws-2"        [(open-unit "u1") {:command :retract-unit-goal :unit "u1"} {:command :close-workstream}
                       {:command :reopen-workstream} (open-unit "u2")]
   work-k             [uow up own-job {:command :admit-job :job "own"} (client-job work-k :unit-of-work "review")
                       {:command :admit-job :job "review"} (ended "review") (ended "own") down]
   "work:nido/failed" [(assoc uow :spec spec) (assoc up :outcome :failed :cwd nil)]
   "work:nido/late"   [uow up own-job {:command :admit-job :job "own"}
                       {:command :expire-job :job "own" :clock :budget}]
   "loop:nido/r"      [{:command :open-loop :loop {:id "r" :project "nido" :ws "nido/ws-1" :kind :diff-review
                                                   :target {:base "main"} :started-at "t0"}}
                       {:command :append-record :record {:kind :phase-started :phase :stack} :after 0}
                       {:command :end-loop :status :converged :at "t1"}]
   "journal:nido/j"   [{:command :open-journal :journal {:project "nido" :name "j"}}
                       {:command :append-record :record {:kind :landing :commit "c1"} :after 0}]
   "session:nido/i"   [{:command :open-session :session {:id "session:nido/i" :project "nido" :instance-id "i"}}
                       {:command :open-job :job "pg" :type :service/pg :spec {}
                        :owner {:kind :session :id "session:nido/i"}}]
   "operator:clutch"  [{:command :open-operator :operator {:id "operator:clutch"}}
                       (client-job "operator:clutch" :operator "check")]
   d/release-stream   [{:command :record-running-release :release "r1"}
                       {:command :record-running-release :release "r2"}]
   d/triggers-stream  [{:command :record-triggers
                        :triggers {"nido" [{:name "nightly" :enabled? true :schedule {:at "00:00" :on #{:mon}}}]
                                   "brian" []}}
                       {:command :record-triggers :triggers {"brian" [{:name "triage" :enabled? false}]}}]})

(def ^:private start 1000000000000)
(def ^:private day 86400000)

(defn- transactions
  "The log the interleaved `acts` ([stream command] …) leave, one transaction each, `gap` answering
   how long after the one before each commits: {:txs [changes …] :blobs <the store their blobs are in>}. Throws on
   a command the domain refuses: a script says only what the core would commit."
  [acts gap]
  (let [blobs (blob/memory)
        put #(blob/put! blobs (vocab/blob-bytes %))]
    (loop [acts acts tx 1 at start ctx {} states {} out []]
      (if-let [[k command] (first acts)]
        (let [[s events refused] (d/step (get states k d/empty-state) (assoc command :now at :stream k))
              _ (when refused (throw (ex-info (str k " refused " (:command command)) {:refused refused})))
              {:keys [ctx rows]} (facts/translate ctx k tx events put)]
          (recur (rest acts) (inc tx) (+ at (gap)) ctx (assoc states k s)
                 (conj out (into [{:op :assert :rel :tx-meta :key [(str "c" tx)]
                                   :row {:cmd (str "c" tx) :tx tx :ws k :at at}}]
                                 (map-indexed (fn [i [rel row]]
                                                {:op :assert :rel rel :key [k tx i]
                                                 :row (assoc row :ws k :tx tx :i i :f rel)}))
                                 rows))))
        {:txs out :blobs blobs}))))

(defn- interleaved
  "Every script's acts in one order drawn with `r`, each script's own order kept."
  [^java.util.Random r]
  (loop [left (into (sorted-map) scripts) out []]
    (if (empty? left)
      out
      (let [ks (vec (keys left)) k (nth ks (.nextInt r (count ks))) [c & more] (get left k)]
        (recur (if more (assoc left k more) (dissoc left k)) (conj out [k c]))))))

;; ── the engines ──────────────────────────────────────────────────────────────

(defn- with-engines
  "Call `(f step! kept-engine whole-engine)` over the log `txs`: `step!` moves both one transaction
   on. The first runs nido's vocabulary as declared, with a store to evict to; the second derives
   and holds every stream."
  [{:keys [txs blobs]} f]
  (let [dir (str (Files/createTempDirectory "residency" (make-array FileAttribute 0)))
        lg (log/open (str dir "/log.db") kept {:blobs blobs})
        all (log/open (str dir "/whole.db") whole {:blobs blobs})
        g (groups/open-store (str dir "/store.db"))]
    (try
      (binding [fold/*fetch* #(vocab/blob-value (blob/fetch blobs %))]
        (let [e (:ok (store/cold-start {:log lg :vocab kept :store g :policies {}}))
              w (engine/engine {:log all :vocab whole :policies {}})
              left (atom txs)
              step! (fn []
                      (let [cs (first @left)]
                        (swap! left rest)
                        (doseq [r [(log/append! lg cs) (log/append! all cs) (engine/step! e) (engine/step! w)]]
                          (when (:failed r) (throw (ex-info "a step failed" r))))))]
          (f step! e w)))
      (finally (groups/close-store! g) (log/close! lg) (log/close! all)))))

(defn- heads [e] (:ok (engine/read-rel e :ws-state {:part :head})))
(defn- state-of [e k] (fold/state (engine/fold-accumulator (engine/value e) :ws-state [k])))
(defn- evicted [e] (or (:evicted (:state (engine/value e))) #{}))

(defn- run-seed
  "One log stepped through both engines, the kept one swept or a stream of it evicted between steps:
   {:bad every disagreement :swept the streams a sweep found ended or idle}."
  [seed]
  (let [r (java.util.Random. seed)
        {:keys [txs] :as history} (transactions (interleaved r) #(long (+ 2000 (* day (.nextInt r 4)))))
        bad (atom []) swept (atom {:ended #{} :idle #{}})]
    (with-engines history
      (fn [step! e w]
        (dotimes [n (count txs)]
          (step!)
          (case (.nextInt r 3)
            0 (let [{:keys [ended idle]} (engine/sweep! e)]
                (swap! swept #(-> % (update :ended into ended) (update :idle into idle))))
            1 (let [ks (vec (sort (remove (evicted e) (keys (:dir (:state (engine/value e)))))))]
                (when (seq ks) (engine/evict! e [(nth ks (.nextInt r (count ks)))])))
            nil)
          (when-not (= (heads e) (into {} (filter (fn [[[k _] _]] (streams/read? k))) (heads w)))
            (swap! bad conj {:at n :heads (heads e)})))
        (doseq [k (keys scripts) :when (streams/read? k)]
          (let [held (state-of w k)]
            (when-not (and (seq held) (= held (state-of e k))) (swap! bad conj {:state k}))))))
    {:bad @bad :swept @swept}))

(def ^:private seeds (range 1 21))

(defn- agreement
  "Every seed's run in one: the disagreements, and what the sweeps found."
  []
  (let [rs (mapv run-seed seeds)]
    {:bad (vec (mapcat :bad rs))
     :ended (into #{} (mapcat (comp :ended :swept)) rs)
     :idle (into #{} (mapcat (comp :idle :swept)) rs)}))

(deftest streams-that-leave-memory-answer-as-if-they-had-stayed
  (let [{:keys [bad ended idle]} (agreement)]
    (is (empty? bad) (pr-str (take 2 bad)))
    (testing "every way a stream ends was swept, and nothing else read as ended"
      (is (= #{"nido/ws-2" work-k "work:nido/failed" "work:nido/late" "loop:nido/r"} ended)))
    (is (contains? idle "journal:nido/j") "a journal never ends: it leaves by being idle")))

;; ── a unit of work read as over too early ────────────────────────────────────

(defn- early-end
  "A unit of work whose client Job ends while its own runs, swept then: what a sweep found at each
   point, and the stream's state read back beside the one that never left."
  []
  (with-engines (transactions (map #(vector work-k %) (get scripts work-k)) (constantly 1000))
    (fn [step! e w]
      (dotimes [_ 6] (step!))
      (let [before (:ended (engine/sweep! e))
            _ (step!)
            early (:ended (engine/sweep! e))
            away? (contains? (evicted e) work-k)
            own #(get-in % [:jobs "own" :status])
            read-back (state-of e work-k)
            reference (state-of w work-k)
            _ (engine/sweep! e)
            again? (contains? (evicted e) work-k)
            _ (step!)
            written (state-of e work-k)]
        {:before before :early early :away? away? :own (own read-back)
         :read-same? (= read-back reference) :again? again?
         :written-same? (= written (state-of w work-k)) :own-after (own written)}))))

(deftest a-client-jobs-end-lets-a-running-unit-of-work-leave-and-changes-no-answer
  (let [{:keys [before early away? own read-same? again? written-same? own-after]} (early-end)]
    (is (empty? before) "both its Jobs run")
    (is (= [work-k] early) "the client Job's end reads as the stream's")
    (is away?)
    (is (= :running own) "its own Job still runs, read back from the store")
    (is read-same? "the read answers what an engine that never let it go answers")
    (is again? "and it leaves again at the next sweep")
    (is written-same? "its next fact loads it, and is folded onto what it held")
    (is (= :completed own-after))))

(deftest no-key-moves-between-the-inputs-of-a-union
  (let [{:keys [base derived]} vocab/declaration
        unions (for [[rel d] derived :when (:union d)] [rel (:union d)])]
    (is (seq unions))
    (doseq [[rel inputs] unions]
      (is (every? #(true? (get-in base [% :append-only])) inputs)
          (str rel " is of relations no row ever leaves")))
    (testing "the log refuses what would move one"
      (let [lg (log/in-memory (:ok (mvocab/vocabulary vocab/declaration)))]
        (is (:ok (log/append! lg [{:op :assert :rel :loop-ended :key ["p/ws" 1 0] :row {:status :clear :at 1 :rounds nil}}])))
        (is (= :append-only
               (get-in (log/append! lg [{:op :retract :rel :loop-ended :key ["p/ws" 1 0]}]) [:failed :rule])))))))
