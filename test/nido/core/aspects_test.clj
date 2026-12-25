(ns nido.core.aspects-test
  "The parts a workstream's state is cut into, over states built here as plain values: a reading of
   them is the reading of the state whole."
  (:require
   [clojure.test :refer [deftest is testing]]
   [clojure.test.check :as tc]
   [clojure.test.check.generators :as gen]
   [clojure.test.check.properties :as prop]
   [nido.coordinator.reading.card :as card]
   [nido.core.answers :as answers]
   [nido.core.aspects :as aspects]
   [nido.core.domain :as d]
   [nido.core.domain-test :as dt]
   [nido.core.facts :as facts]
   [nido.core.fold :as fold]
   [nido.platform.clutch :as clutch]))

(def ^:private identity-of {:project :nido :external-refs []})

(defn- cut
  "The aspects of a stream whose state is `st`, by name, its paths resolved by `resolve-paths`."
  ([st] (cut st identity))
  ([st resolve-paths]
   (binding [aspects/*resolve* resolve-paths]
     (let [row (aspects/extract {:state st} ["nido/ws-1" :view])]
       (into {} (map (juxt :aspect identity))
             (aspects/aspects {:ws "nido/ws-1"} {:view (when row {["nido/ws-1" :view] row})}))))))

(defn- stateless [answer] (dissoc answer :state))

(defn- differences
  "What a reading of `st`'s aspects says otherwise than one of `st` whole."
  [st]
  (let [{:keys [core sessions units]} (cut st)]
    (into {} (remove (fn [[_ [a b]]] (= a b)))
          {:core     [(stateless (:core core)) (stateless (answers/of st))]
           :settled  [(stateless (:settled core)) (stateless (answers/settled st))]
           :failures [(card/conductor-failures (get-in core [:core :state])) (card/conductor-failures st)]
           :rebases  [(d/rebases-owed (get-in core [:core :state])) (d/rebases-owed st)]
           :claim    [(get-in core [:core :state :review-claim]) (:review-claim st)]
           :sessions [(:sessions sessions) (answers/unit-sessions st)]
           :units    [(:units units) (answers/units st)]})))

(defn- state-of [commands]
  (reduce (fn [st c]
            (let [[s _ refused] (d/step st (assoc (dt/resolve-command st c) :now 1000 :stream "nido/ws-1"))]
              (if refused st s)))
          (assoc d/empty-state :identity identity-of)
          commands))

(deftest the-aspects-of-a-state-read-as-the-state-does
  (let [r (tc/quick-check 200 (prop/for-all [commands (gen/vector dt/gen-command 0 60)]
                                (empty? (differences (state-of commands)))))]
    (is (:pass? r) (pr-str (get-in r [:shrunk :smallest])))))

;; ── what no generated history reaches ────────────────────────────────────────

(defn- unit [id & [more]] (merge {:id id :project "nido" :status :open :session {:status :ready}} more))
(defn- with-units [& us] (assoc d/empty-state :identity identity-of :units (into {} (map (juxt :id identity)) us)))

(deftest a-change-in-the-landing-queue-is-in-what-is-read
  ;; the unit owes a rebase, which its first turn waits for, unless the queue is moving its change
  (let [st     (assoc (with-units (unit "u" {:first-job {:spec dt/spec}}))
                      :mains {"nido" {:commit "c2" :observed-at 1}})
        queued (assoc st :queued-landing {:unit "u" :place 1 :step :waiting :interrupted 0})]
    (is (not= (d/activity st) (d/activity queued)) "the queue decides what the core is doing")
    (is (= {} (differences st) (differences queued)))
    (is (= (d/activity queued) (get-in (cut queued) [:core :core :activity])))
    (is (get-in (cut queued) [:core :core :moves-on?]))))

(deftest an-attempt-cancelled-and-still-alive-is-stuck-in-what-is-read
  (let [job {:id "t1" :unit "u" :status :cancelled :attempt 1 :started 1 :launch {:attempt 1 :enclosure "e"}
             :machine {:state :cancelled :attempts [{:n 1}]} :stuck {:attempt 1 :reason :alive}}
        st  (assoc (with-units (unit "u")) :jobs {"t1" job "t2" {:id "t2" :unit "u" :status :completed :attempt 1 :exited 1 :started 2}})]
    (is (= :stuck (:kind (d/activity st))))
    (is (= {} (differences st)))))

(deftest every-turn-that-stopped-the-conductor-is-in-what-is-read
  (let [turn (fn [n status] [(str "t" n) {:id (str "t" n) :status status :attempt 1 :exited 1 :started n
                                          :detail {:reason :deadline :stderr (str "e" n)}}])
        st   (assoc (with-units (unit "u")) :conductor-stopped? true
                    :jobs (into {} [(turn 1 :failed) (turn 2 :completed) (turn 3 :failed) (turn 4 :cancelled) (turn 5 :failed)]))]
    (is (= ["t3" "t5"] (map :turn (card/conductor-failures st))))
    (is (= {} (differences st)))
    (testing "and nothing of the turns before it, however many"
      (is (= #{"t2" "t3" "t4" "t5"} (set (keys (get-in (cut st) [:core :core :state :jobs]))))))))

(deftest a-turn-that-asked-and-then-failed-ends-the-failures-in-what-is-read
  (let [turn (fn [n status & ends]
               [(str "t" n) {:id (str "t" n) :status status :attempt (count ends) :exited (count ends) :started n
                             :machine {:state status
                                       :attempts (vec (map-indexed (fn [i e] {:n (inc i) :ended e :detail {:reason :deadline}}) ends))}}])
        st   (fn [& turns] (assoc (with-units (unit "u")) :conductor-stopped? true :jobs (into {} turns)))
        said (fn [st] (map (juxt :turn :attempt) (card/conductor-failures st)))
        asked     (st (turn 1 :failed :failed) (turn 2 :failed :held :failed) (turn 3 :failed :failed))
        cancelled (st (turn 1 :failed :failed) (turn 2 :cancelled :held :cancelled) (turn 3 :failed :failed))
        refused   (st (turn 1 :failed :failed) (turn 2 :failed :pending :failed))]
    (is (= [["t2" 2] ["t3" 1]] (said asked)))
    (is (= [["t3" 1]] (said cancelled)))
    (is (= [["t1" 1] ["t2" 2]] (said refused)) "an attempt the host refused resources to ends nothing")
    (doseq [s [asked cancelled refused]]
      (is (= {} (differences s))))))

(deftest a-landing-that-failed-under-the-grant-held-is-in-what-is-read
  (let [ended (fn [n occ] [(str "t" n) {:id (str "t" n) :unit "u" :status :failed :attempt 1 :exited 1 :started n
                                        :ended-under-merge? true :merge-occurrence occ}])
        later [["t8" {:id "t8" :unit "u" :status :completed :attempt 1 :exited 1 :started 8}]]
        st    (assoc (with-units (unit "u")) :grants {:merge {:by "p" :occurrence 2}} :jobs (into {} (concat [(ended 1 1) (ended 2 2)] later)))]
    (is (:landing-failed? (first (answers/units st))))
    (is (= {} (differences st)))))

(deftest a-question-answered-or-withdrawn-is-in-nothing-that-is-read
  (let [job  {:id "t1" :unit "u" :status :running :attempt 1 :started 1 :launch {:attempt 1 :enclosure "e"}}
        ask  (fn [id status] [id {:id id :binds #{"t1"} :concerns nil :status status :content {:question id}}])
        shut (assoc (with-units (unit "u")) :jobs {"t1" job}
                    :operator-asks (into {} [(ask "a1" :answered) (ask "a2" :withdrawn)]))
        open (update shut :operator-asks conj (ask "a3" :open))
        asks #(set (keys (get-in (cut %) [:core :core :state :operator-asks])))]
    (is (= {} (differences shut) (differences open)))
    (is (= ["a3"] (map :id (get-in (cut open) [:core :core :questions]))))
    (testing "however many were asked, the view holds those open"
      (is (= #{} (asks shut)))
      (is (= #{"a3"} (asks open))))))

;; ── what a fact moves ────────────────────────────────────────────────────────

(defn- untouched-moves
  "Over the log `commands` leave, folded a transaction at a time as the engine folds it: every
   transaction that changed the view and none of whose facts touches it, by its facts' families."
  [commands]
  (let [blobs (atom {})
        put   (fn [v] (let [d (str "d" (count @blobs))] (swap! blobs assoc d v) d))
        ws    "nido/ws-1"
        k     [ws :view]]
    (binding [fold/*fetch* #(get @blobs %)]
      (loop [cs commands tx 1 ctx {} st (assoc d/empty-state :identity identity-of) acc {:state st} moved [] n 0 no []]
        (if-let [c (first cs)]
          (let [now (* 1000 tx)
                [s events refused] (d/step st (assoc (dt/resolve-command st c) :now now :stream ws))]
            (if (or refused (empty? events))
              (recur (rest cs) (inc tx) ctx st acc moved n (cond-> no refused (conj refused)))
              (let [{:keys [ctx rows]} (facts/translate ctx ws tx events put)
                    rows (map-indexed (fn [i [rel row]] (assoc row :ws ws :tx tx :i i :f rel)) rows)
                    acc' (reduce fold/add acc rows)
                    changed? (not= (aspects/extract acc k) (aspects/extract acc' k))
                    named?   (some #{k} (mapcat aspects/touches rows))]
                (recur (rest cs) (inc tx) ctx s acc'
                       (cond-> moved (and changed? (not named?)) (conj (mapv :f rows)))
                       (cond-> n changed? inc) no))))
          {:moved moved :changed n :refused no})))))

(def ^:private ledger-commands
  "Entries that move what the workstream was closed for, and one that moves the ledger alone."
  (let [append (fn [after entry] {:command :append-entry :after after :row {:kind (:format entry) :at "t" :ext "edn"}
                                  :content (pr-str entry)})]
    [{:command :open-unit :unit "u1" :project "u1" :goal "g"}
     (append 0 {:format :note :text "n"})
     {:command :retract-unit-goal :unit "u1"}
     {:command :close-workstream}
     (append 1 {:format :closed :outcome :dismissed :by :nido})
     (append 2 {:format :reopened :stage :triaging :by :person})
     {:command :reopen-workstream}
     (append 3 {:format :phase-gate :design {:seq 1} :phase 1 :opens "p" :evidence "e"})]))

(deftest a-fact-that-moves-the-view-names-it
  (let [changed (atom 0)
        r (tc/quick-check 100 (prop/for-all [commands (gen/vector dt/gen-command 0 40)]
                                (let [{:keys [moved] n :changed} (untouched-moves commands)]
                                  (swap! changed + n)
                                  (empty? moved))))]
    (is (:pass? r) (pr-str (get-in r [:shrunk :smallest])))
    (is (pos? @changed) "histories that move views were walked"))
  (let [{:keys [moved changed refused]} (untouched-moves ledger-commands)]
    (is (= [] refused moved))
    (is (< 3 changed) "an entry alone moved it too")))

;; ── what the core's readers name of a state ──────────────────────────────────

(defn- named-by
  "The keys `f` looks up in a state that answers as `st` does."
  [st f]
  (let [named (atom #{})]
    (f (reify clojure.lang.ILookup
         (valAt [_ k] (swap! named conj k) (get st k))
         (valAt [_ k d] (swap! named conj k) (get st k d))))
    @named))

(deftest a-view-holds-every-key-the-core-s-readers-name
  (let [open  (with-units (unit "u" {:first-job {:spec dt/spec}}))
        named (into #{} (mapcat (fn [st] (mapcat #(named-by st %) [answers/of answers/units answers/unit-sessions d/rebases-owed])))
                    [open
                     (assoc open :closed? true :operator-asks {"a" {:id "a" :status :open}})
                     (assoc open :grants {:merge {:by "p" :occurrence 1}} :queued-landing {:unit "u" :step :waiting})])]
    ;; a state holding :unit-of-work is a UnitOfWork's, which is no workstream; :discarded? is what
    ;; leaves a stream without a view at all
    (is (= #{} (reduce disj named (conj aspects/view-keys :jobs :unit-of-work :discarded?))))
    (is (every? named [:queued-landing :closed-as :mains :inbox]) "and the readers were asked far enough")))

;; ── streams that are none, and paths ─────────────────────────────────────────

(deftest a-stream-that-is-no-workstream-has-no-aspect
  (is (= {} (cut d/empty-state)))
  (is (= {} (cut (assoc (with-units (unit "u")) :discarded? true))))
  (is (= #{:live :record :sessions :units :core} (set (keys (cut (with-units)))))))

(deftest a-path-a-session-was-recorded-with-is-handed-to-the-resolver-as-one
  (let [st (with-units (unit "in" {:session {:status :ready :cwd "wt/in" :writable ["wt/in" "." "/abs"]}})
                       (unit "out" {:session {:status :ready :cwd "/abs/out"}}))
        seen (atom nil)
        resolved (cut st (fn [v] (reset! seen (:units v)) (clutch/resolve-home-refs "/home" v)))]
    (is (= {:cwd {:home-relative "wt/in"} :writable [{:home-relative "wt/in"} {:home-relative ""} "/abs"]}
           (select-keys (get-in @seen ["in" :session]) [:cwd :writable])))
    (is (= {:cwd "/home/wt/in" :writable ["/home/wt/in" "/home" "/abs"]}
           (select-keys (get-in resolved [:core :core :state :units "in" :session]) [:cwd :writable])))
    (is (= [["in" "/home/wt/in"] ["out" "/abs/out"]] (map (juxt :name :cwd) (get-in resolved [:sessions :sessions])))
        "every aspect is made of the resolved view")
    (is (= "wt/in" (get-in st [:units "in" :session :cwd])) "the state keeps it as the log does")))

(deftest a-view-cut-with-nothing-to-resolve-its-paths-refuses
  (let [row (aspects/extract {:state (with-units)} ["nido/ws-1" :view])]
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"nothing bound"
                          (aspects/aspects {:ws "nido/ws-1"} {:view {["nido/ws-1" :view] row}})))))
