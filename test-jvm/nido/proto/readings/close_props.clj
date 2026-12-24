(ns nido.proto.readings.close-props
  "What a workstream was closed for, held in the engine's :core aspect, against the core's own state:
   histories of closes, dismissals, restores and questions are walked one commit at a time
   (`histories/walk`), and after each every aspect the commit's facts did not name
   (`rv/ws-touches`) is extracted again, and the board row and the open asks are compared with
   today's.

   `cases` state what the workstream's state owes at the end — what it was closed for, what the core
   is doing on it, and whether what its conductor has not heard is quiet — so a rule both sides got
   wrong is caught too; `run` adds generated histories."
  (:require [nido.core.domain :as d]
            [nido.core.vocab :as cv]
            [nido.libraries.murmur.engine :as engine]
            [nido.libraries.murmur.log :as mlog]
            [nido.proto.readings.bench :as bench]
            [nido.proto.readings.histories :as histories]
            [nido.proto.readings.oracle :as oracle]
            [nido.proto.readings.vocab :as rv]))

(def ^:private a "p/ws-20260101-a00001")
(def ^:private b "p/ws-20260101-b00001")

;; ── what is done, each a [stream command] ────────────────────────────────────

(defn- append [k kind entry] [k {:command :append-entry :kind kind :entry (assoc entry :format kind)}])
(defn- ledger-close [k outcome] (append k :closed {:outcome outcome :by :nido}))
(defn- ledger-reopen [k] (append k :reopened {:stage :triaging :by :person}))
(defn- phase-gate [k] (append k :phase-gate {:design {:seq 1} :phase 1 :opens "the next phase" :evidence "it held"}))
(defn- core-close
  ([k] [k {:command :close-workstream}])
  ([k outcome] [k {:command :close-workstream :outcome outcome}]))
(defn- core-dismiss [k] [k {:command :close-workstream :stop? true :outcome :dismissed}])
(defn- core-reopen [k] [k {:command :reopen-workstream}])
(defn- notice [k id] [k {:command :post-notice :notice id :text "Something happened."}])
(defn- chat [k id] [k {:command :post-chat :message id :text "Look at this again."}])

(defn- starts
  "The conductor of `k` starts turn `job`, admitted at once."
  [k job]
  [[k {:command :start-job :job job :unit nil :spec {:executor :fake :instructions "go on"}}]
   [k {:command :admit-job :job job}]])

(defn- asks
  "Turn `job` of `k`'s conductor ends in a question, put to the person as `ask`."
  [k job ask]
  [[k {:command :record-outcome :job job :outcome :asked :call {:id (str job " call") :question "Did it hold?"}}]
   [k {:command :raise-operator-ask :ask ask :binds [job]
       :content {:question "Did it hold?" :explored "The figures of a week."
                 :options [{:option "Yes" :consequence "The next phase opens."}] :recommendation "Yes"}}]])

(defn- answers [k ask] [k {:command :answer-operator-ask :ask ask :answer "Yes" :by :person}])

(defn- born
  "Workstream `k`, nido's recipe running on it."
  [k]
  [[k {:command :create-workstream :identity {:project :p :created-at "2026-01-01T00:00:00Z"}
       :binding {:qa false :landing :pr-auto}}]
   (append k :activated {:by :person})])

(defn- asked-between-phases
  "`a` closed between phases while its conductor's turn still ran, which then asked."
  [& closes]
  (concat (starts a "k1") closes (asks a "k1" "q1")))

(def cases
  "What is done to workstream `a` once it is born, and what its state owes at the end:
   [history closed-as activity quiet], `quiet` whether each unheard item is :quiet?, what the person
   said last."
  {"closed done, in the core and on its ledger"
   [[(core-close a :done) (ledger-close a :done)] :done nil []]
   "closed by the core saying nothing, its ledger saying what for"
   [[(core-close a) (ledger-close a :dropped)] :dropped nil []]
   "dismissed with an item its conductor has not heard"
   [[(notice a "n1") (core-dismiss a) (ledger-close a :dismissed)] :dismissed nil [true]]
   "dismissed on its ledger alone, the core having closed it saying nothing"
   [[(notice a "n1") (core-close a) (ledger-close a :dismissed)] :dismissed nil [true]]
   "dismissed and restored, its unheard item still quiet"
   [[(notice a "n1") (core-dismiss a) (ledger-close a :dismissed) (core-reopen a) (ledger-reopen a)]
    nil :deciding [true]]
   "dismissed, spoken to, and restored: what the person said is no longer quiet"
   [[(notice a "n1") (core-dismiss a) (ledger-close a :dismissed) (chat a "m1") (core-reopen a) (ledger-reopen a)]
    nil :deciding [true false]]
   "restored on its ledger, the core still holding it closed"
   [[(notice a "n1") (core-dismiss a) (ledger-close a :dismissed) (ledger-reopen a)] nil nil [true]]
   "a question between phases, the core's close saying so"
   [(asked-between-phases (core-close a :between-phases) (ledger-close a :between-phases))
    :between-phases :asking []]
   "a question between phases, only the ledger's close saying so"
   [(asked-between-phases (core-close a) (ledger-close a :between-phases)) :between-phases :asking []]
   "a question between phases whose workstream is then closed for good on its ledger"
   [(concat (asked-between-phases (core-close a :between-phases) (ledger-close a :between-phases))
            [(ledger-close a :done)])
    :done nil []]
   "a question between phases, the next phase's gate recorded before the core reopened"
   [(concat (asked-between-phases (core-close a :between-phases) (ledger-close a :between-phases)) [(phase-gate a)])
    nil nil []]
   "a question between phases, open again"
   [(concat (asked-between-phases (core-close a :between-phases) (ledger-close a :between-phases))
            [(phase-gate a) (core-reopen a)])
    nil :asking []]})

;; ── a history, compared ──────────────────────────────────────────────────────

(defn- stale-aspects
  "Every aspect of a stream transaction `changes` moved that none of its facts named, and that
   extracting again from the stream's accumulator gives otherwise than engine `e` holds."
  [e changes]
  (reset! @#'rv/completed-cache [nil nil])
  (vec (for [[ws cs] (group-by #(get-in % [:row :ws]) (filter #(contains? cv/families (:rel %)) changes))
             :let [named (into #{} (comp (mapcat #(rv/ws-touches (assoc (:row %) :f (:rel %)))) (map second)) cs)
                   acc (engine/fold-accumulator (engine/value e) :ws-state [ws])
                   held (into {} (map (juxt :aspect identity))
                              (vals (@#'bench/read-ok-where e :ws-state {:ws ws})))]
             aspect (remove named rv/aspects)
             :when (not= (get held aspect) (some-> (rv/ws-extract acc [ws aspect]) mlog/admitted))]
         {:stale aspect :ws ws :facts (mapv (juxt :rel (comp :kind :row)) cs)})))

(defn- answered
  "What engine `e` holds of workstream `k`, as `cases` states it: [closed-as activity quiet]."
  [e k]
  (let [st (:state (first (vals (@#'bench/read-ok-where e :ws-core {:ws k}))))]
    [(:closed-as st) (:kind (d/activity st))
     (mapv (comp boolean :quiet?) (sort-by (comp #(if (= :chat (:kind %)) 1 0)) (vals (:inbox st))))]))

(defn step-history
  "`history` walked, :failed naming each aspect left stale and each board row or open ask the engine
   and today's functions answer otherwise, :met what it passed through and :answered what the engine
   holds of `a` (`answered`) at the end."
  [history]
  (let [out (histories/walk
             history {:failed [] :met #{}}
             (fn [out {:keys [n command store engine changes]}]
               (let [mine (bench/engine-readings engine)
                     answer (oracle/whole-answer store)]
                 (reduce (fn [out k]
                           (let [today (:readings (oracle/readings store answer k))
                                 [closed-as activity quiet] (answered engine k)]
                             (cond-> (update out :failed into
                                             (for [r [:board-row :open-asks]
                                                   :when (not= (get-in mine [k r]) (get today r))]
                                               {:after n :command command :ws k :reading r
                                                :engine (get-in mine [k r]) :today (get today r)}))
                               (and (= :between-phases closed-as) (= :asking activity)) (update :met conj :asked-between-phases)
                               (and (= :dismissed closed-as) (some true? quiet)) (update :met conj :dismissed-unheard)
                               (and (= :deciding activity) (some true? quiet))   (update :met conj :restored))))
                         (update (assoc out :answered (answered engine a))
                                 :failed into (map #(assoc % :after n :command command)) (stale-aspects engine changes))
                         (oracle/workstream-keys store)))))]
    (cond-> out (seq (:undeclared out)) (update :failed conj {:undeclared (:undeclared out)}))))

;; ── generated histories ──────────────────────────────────────────────────────

(defn- steps
  "Every step the generator may take on workstream `k` in state `st` as its `i`th, each a run of
   commands, one that is to come up more often there more than once: what its state is open to, so a
   turn asks only while it runs, an ask is answered while it is open and a closed workstream reopens.
   A turn still running on a closed workstream mostly asks next, the one way to a question between
   phases, since a close withdraws every ask already open. `pick` draws the outcome a close names."
  [pick i k st]
  (let [turn (some #(when (and (nil? (:unit %)) (= :running (:status %))) (:id %)) (vals (:jobs st)))
        ask (:id (first (d/awaiting-person st)))
        outcome #(pick [:done :dropped :dismissed :between-phases :between-phases :between-phases])
        dismissed [(core-dismiss k) (ledger-close k :dismissed)]]
    (concat
     [[(chat k (str "m" i))]
      [(ledger-close k (outcome))]
      [(pick [(phase-gate k) (ledger-reopen k)])]]
     (when turn (repeat (if (:closed? st) 4 2) (asks k turn (str "q" i))))
     (when ask [[(answers k ask)]])
     (if (:closed? st)
       (cond-> [[(core-reopen k)] [(core-reopen k) (ledger-reopen k)]]
         (or turn ask) (conj dismissed))
       (concat [[(notice k (str "n" i))] dismissed]
               (repeatedly 2 #(let [o (outcome)] [(pick [(core-close k) (core-close k o)]) (ledger-close k o)]))
               (when-not turn (repeat 4 (starts k (str "k" i)))))))))

(defn- a-history
  "A history of `n` steps over two workstreams, each drawn from what the ones before it left the
   workstream open to (`steps`)."
  [^java.util.Random rng n]
  (let [pick (fn [xs] (nth xs (.nextInt rng (count xs))))
        then (fn [out commands]
               (reduce (fn [{:keys [states history] :as out} [k _ :as command]]
                         (let [m (inc (count history))
                               [state _ refused] (histories/decided (get states k) m command)]
                           (cond-> (assoc out :history (conj history command))
                             (not refused) (assoc-in [:states k] state))))
                       out commands))]
    (:history (reduce (fn [out i]
                        (let [k (pick [a a b])]
                          (then out (pick (vec (steps pick i k (get-in out [:states k])))))))
                      (then {:states {} :history []} (mapcat born [a b]))
                      (range n)))))

(defn run
  "Every case, then seeds 1..`seeds` of `n` generated steps. :ok when each case ends as it owes and
   refuses nothing, both sides agree after every commit, and the generated histories met a dismissal
   with something unheard, a restore of one, and a question between phases."
  [{:keys [seeds n] :or {seeds 8 n 40}}]
  (let [stated (into (sorted-map)
                     (for [[what [more & owed]] cases
                           :let [history (concat (born a) more)
                                 {is :answered :keys [failed refused]} (step-history history)]]
                       [what (cond-> {:owed (vec owed) :answered is
                                      :ok (and (= (vec owed) is) (zero? refused) (empty? failed))}
                               (seq failed) (assoc :failed (vec (take 3 failed)))
                               (pos? refused) (assoc :refused refused))]))
        generated (vec (for [seed (range 1 (inc seeds))]
                         (assoc (step-history (a-history (java.util.Random. seed) n)) :seed seed)))
        met (into #{} (mapcat :met) generated)]
    {:ok (and (every? (comp :ok val) stated) (every? (comp empty? :failed) generated)
              (every? met [:asked-between-phases :dismissed-unheard :restored]))
     :cases stated :seeds seeds :n n :met met
     :commits (reduce + (map :commits generated)) :refused (reduce + (map :refused generated))
     :failed (vec (take 5 (mapcat #(map (fn [f] (assoc f :seed (:seed %))) (:failed %)) generated)))}))
