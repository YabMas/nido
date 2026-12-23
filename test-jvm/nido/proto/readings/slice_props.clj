(ns nido.proto.readings.slice-props
  "A drain's open slices as relations (`nido.proto.readings.across`'s `:slice-shut`, `:open-slice`),
   and the board row that reads them, against today's `work/open-slice?` and board row: a small
   store of its own is written one command at a time, the engine is stepped over its log, and after
   every commit every drain's two answers are compared.

   `cases` are the ways a slice is open or closed, each stated with the answer it owes, so a rule both
   sides got wrong is caught too; `run` adds generated histories, in which slices are closed, reopened
   and discarded in any order, and a drain names some that were never opened."
  (:require [nido.proto.readings.bench :as bench]
            [nido.proto.readings.histories :as histories]
            [nido.proto.readings.oracle :as oracle]))

(def ^:private drains ["p/ws-20260101-d00001" "p/ws-20260101-d00002"])
(def ^:private slices ["p/ws-20260101-a00001" "p/ws-20260101-a00002" "p/ws-20260101-a00003"])
(def ^:private never-opened "p/ws-20260101-a00009")

(defn- id-of [k] (subs k 2))

;; ── what is done, each a [stream command] ────────────────────────────────────

(defn- create [k] [k {:command :create-workstream :identity {:project :p :created-at "2026-01-01T00:00:00Z"}}])
(defn- append [k kind entry] [k {:command :append-entry :kind kind :entry (assoc entry :format kind)}])
(defn- start [drain slice] (append drain :slice-started {:plan 1 :ws-id (id-of slice) :by :coordinator}))
(defn- ledger-close [k outcome] (append k :closed {:outcome outcome :by :nido}))
(defn- ledger-reopen [k] (append k :reopened {:by :nido}))
(defn- core-close [k] [k {:command :close-workstream}])
(defn- core-reopen [k] [k {:command :reopen-workstream}])
(defn- discard [k] [k {:command :discard-workstream}])

(def ^:private d1 (first drains))
(def ^:private a (first slices))
(def ^:private b (second slices))

(defn- a-drain-born
  "Drain `k` with nido's recipe running and nothing under way: its row reads stalled unless a slice
   of it is open, so the board row says which."
  [k]
  [(assoc-in (create k) [1 :binding] {:qa false :landing :pr-auto})
   (append k :drain {:established-by {:ws-id "ws-20260101-e00001"} :by :person})
   (append k :activated {:by :person})])

(def ^:private a-drain
  "A drain that started slice `a`, which was opened."
  (conj (a-drain-born d1) (create a) (start d1 a)))

(def cases
  "Each way the slices of a drain stand: what is done after `a-drain`, and whether one is open."
  {"a slice never closed"                                      [[] true]
   "closed done on its ledger"                                 [[(ledger-close a :done)] false]
   "closed :between-phases on its ledger"                      [[(ledger-close a :between-phases)] true]
   "closed by the core, its ledger recording no closure"       [[(core-close a)] false]
   "closed :between-phases, and by the core"                   [[(ledger-close a :between-phases) (core-close a)] false]
   "closed on its ledger and reopened there"                   [[(ledger-close a :done) (ledger-reopen a)] true]
   "closed by the core and reopened there"                     [[(core-close a) (core-reopen a)] true]
   "discarded, which its ledger's closure goes with"           [[(ledger-close a :done) (discard a)] true]
   "closed by the core, then discarded"                        [[(core-close a) (discard a)] false]
   "one closed, one open"                                      [[(create b) (start d1 b) (core-close a)] true]
   "one closed by its ledger, one by the core"                 [[(create b) (start d1 b) (ledger-close b :dropped) (core-close a)] false]
   "a slice named and never opened"                            [[(core-close a) (start d1 never-opened)] true]
   "the drain itself discarded"                                [[(discard d1)] false]})

;; ── a history, stepped ───────────────────────────────────────────────────────

(defn step-history
  "Walk `history` (`histories/walk`), comparing every drain's open slice and board row with today's
   after each commit: {:commits n :refused n :open {drain bool} :open-seen n :shut-seen n
   :stalled-seen n :failed […]}. A read an engine group makes that no relation declares fails it too."
  [history]
  (let [out (histories/walk
             history {:open-seen 0 :shut-seen 0 :stalled-seen 0 :failed []}
             (fn [out {:keys [n command store engine]}]
               (let [er (bench/engine-readings engine)
                     answer (oracle/whole-answer store)
                     today (into {} (for [k drains] [k (:readings (oracle/readings store answer k))]))
                     differs (for [k drains r [:open-slice :board-row]
                                   :let [mine (get-in er [k r]) theirs (get-in today [k r])]
                                   :when (not= mine theirs)]
                               {:after n :command command :drain k :reading r :engine mine :today theirs})
                     open (into {} (for [k drains] [k (boolean (get-in er [k :open-slice]))]))]
                 (-> out (assoc :open open)
                     (update :open-seen + (count (filter val open)))
                     (update :shut-seen + (count (remove val open)))
                     (update :stalled-seen + (count (filter #(get-in er [% :board-row :row :status :stalled]) drains)))
                     (update :failed into differs)))))]
    (cond-> out (seq (:undeclared out)) (update :failed conj {:undeclared (:undeclared out)}))))

;; ── generated histories ──────────────────────────────────────────────────────

(defn- a-history
  "A history of `n` commands over the two drains and their slices, some refused where they fall."
  [^java.util.Random rng n]
  (let [pick (fn [xs] (nth xs (.nextInt rng (count xs))))
        begin (into (vec (mapcat a-drain-born drains)) (map create) (butlast slices))]
    (into begin
          (repeatedly n (fn []
                          (let [k (pick slices)]
                            (case (int (.nextInt rng 12))
                              (0 1 2) (start (pick drains) (pick (conj slices never-opened)))
                              (3 4)   (ledger-close k (pick [:done :dropped :between-phases :between-phases :orphaned]))
                              5       (ledger-reopen k)
                              (6 7)   (core-close k)
                              8       (core-reopen k)
                              9       (create k)
                              10      (append k :scratch {})
                              11      (if (zero? (.nextInt rng 3)) (discard k) (core-close k)))))))))

(defn run
  "Every case, then seeds 1..`seeds` of `n` generated commands. :ok when each case is answered as it
   owes, both sides agree after every commit, and the histories met drains with an open slice,
   without one, and stalled for want of one."
  [{:keys [seeds n] :or {seeds 6 n 30}}]
  (let [stated (into (sorted-map)
                     (for [[what [more owed]] cases
                           :let [r (step-history (into a-drain more))]]
                       [what (cond-> {:owed owed :answered (get-in r [:open d1]) :ok (and (= owed (get-in r [:open d1]))
                                                                                          (zero? (:refused r)) (empty? (:failed r)))}
                               (seq (:failed r)) (assoc :failed (vec (take 3 (:failed r))))
                               (pos? (:refused r)) (assoc :refused (:refused r)))]))
        generated (vec (for [seed (range 1 (inc seeds))]
                         (assoc (step-history (a-history (java.util.Random. seed) n)) :seed seed)))
        sum (fn [k] (reduce + 0 (map k generated)))]
    {:ok (and (every? (comp :ok val) stated) (every? (comp empty? :failed) generated)
              (pos? (sum :open-seen)) (pos? (sum :shut-seen)) (pos? (sum :stalled-seen)))
     :cases stated :seeds seeds :n n :commits (sum :commits) :refused (sum :refused)
     :open-seen (sum :open-seen) :shut-seen (sum :shut-seen) :stalled-seen (sum :stalled-seen)
     :failed (vec (take 5 (mapcat #(map (fn [f] (assoc f :seed (:seed %))) (:failed %)) generated)))}))
