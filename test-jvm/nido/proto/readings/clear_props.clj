(ns nido.proto.readings.clear-props
  "Whether a drain's clearance of a slice stands, as the engine's `:cleared` holds it, against
   today's `drain/slice-position`: histories of clearances and returns are walked one commit at a
   time (`histories/walk`), and after each every slice's position is compared.

   `cases` state the position each history leaves the slice at, so a rule both sides got wrong is
   caught too; `run` adds generated histories."
  (:require [nido.proto.readings.bench :as bench]
            [nido.proto.readings.histories :as histories]
            [nido.proto.readings.oracle :as oracle]))

(def ^:private drain "p/ws-20260101-d00001")
(def ^:private other-drain "p/ws-20260101-d00002")
(def ^:private a "p/ws-20260101-a00001")
(def ^:private b "p/ws-20260101-a00002")
(def ^:private slices [a b])

(defn- id-of [k] (subs k 2))

;; ── what is done, each a [stream command] ────────────────────────────────────

(defn- create [k] [k {:command :create-workstream :identity {:project :p :created-at "2026-01-01T00:00:00Z"}
                      :binding {:qa false :landing :pr-auto}}])
(defn- append [k kind entry] [k {:command :append-entry :kind kind :entry (assoc entry :format kind)}])
(defn- clears
  ([slice] (clears drain slice))
  ([d slice] (append d :slice-cleared {:slice (id-of slice) :by :coordinator})))
(defn- returns
  ([slice] (returns drain slice))
  ([d slice] (append d :slice-returned {:slice (id-of slice) :note "It still owes a test." :by :coordinator})))
(defn- discard [k] [k {:command :discard-workstream}])

(def ^:private born
  "Two drains, the person's to land from, and two slices of the first."
  (concat (mapcat (fn [d] [(create d) (append d :drain {:established-by {:ws-id "ws-20260101-e00001"} :by :person})])
                  [drain other-drain])
          (mapcat (fn [s] [(create s) (append s :slice {:drain (id-of drain) :recipe 1 :plan 1})]) slices)))

(def cases
  "What is done after `born`, and the position it leaves slice `a` at: :slice-cleared while a
   clearance of it stands, else :slice-started, its own ledger recording no work."
  {"never cleared"                                   [[] :slice-started]
   "cleared"                                         [[(clears a)] :slice-cleared]
   "cleared, then returned"                          [[(clears a) (returns a)] :slice-started]
   "cleared, returned, cleared again"                [[(clears a) (returns a) (clears a)] :slice-cleared]
   "cleared, returned, cleared again, returned again"
   [[(clears a) (returns a) (clears a) (returns a)] :slice-started]
   "returned before any clearance, then cleared"     [[(returns a) (clears a)] :slice-cleared]
   "cleared twice, returned once"                    [[(clears a) (clears a) (returns a)] :slice-started]
   "cleared, another slice returned"                 [[(clears a) (clears b) (returns b)] :slice-cleared]
   "cleared, returned by a drain that is not its own" [[(clears a) (returns other-drain a)] :slice-cleared]
   "cleared by a drain that is not its own"          [[(clears other-drain a)] :slice-started]
   "cleared by its own drain and another, returned by its own"
   [[(clears other-drain a) (clears a) (returns a)] :slice-started]
   "cleared, its drain discarded"                    [[(clears a) (discard drain)] :slice-started]})

;; ── a history, compared ──────────────────────────────────────────────────────

(defn step-history
  "`history` walked: :positions each slice's as the engine holds it at the end, :failed each slice
   the engine and today's function place otherwise after a commit, :met what the walk passed through —
   a return that withdrew a clearance (:returned), and a clearance standing after one
   (:cleared-again). A read the slice's position makes that no relation declares fails it too."
  [history]
  (let [out (histories/walk
             history {:positions {} :withdrawn #{} :failed [] :met #{}}
             (fn [{:keys [positions withdrawn] :as out} {:keys [n command store engine]}]
               (let [mine (bench/engine-readings engine)
                     answer (oracle/whole-answer store)
                     now (into {} (for [s slices] [s (get-in mine [s :slice-position])]))
                     kind (:kind (second command))
                     turned (fn [from to] (into #{} (filter #(and (= from (positions %)) (= to (now %)))) slices))
                     lost (if (= :slice-returned kind) (turned :slice-cleared :slice-started) #{})
                     again (if (= :slice-cleared kind) (filter withdrawn (turned :slice-started :slice-cleared)) [])]
                 (-> out
                     (assoc :positions now)
                     (update :withdrawn into lost)
                     (update :met into (concat (when (seq lost) [:returned]) (when (seq again) [:cleared-again])))
                     (update :failed into
                             (for [s slices
                                   :let [today (get-in (oracle/readings store answer s) [:readings :slice-position])]
                                   :when (not= (now s) today)]
                               {:after n :command command :slice s :engine (now s) :today today}))))))
        undeclared (filterv #(= :slice-position (first %)) (:undeclared out))]
    (cond-> out (seq undeclared) (update :failed conj {:undeclared undeclared}))))

;; ── generated histories ──────────────────────────────────────────────────────

(defn- a-history
  "A history of `n` commands over the drains and slices, mostly of the slices' own drain."
  [^java.util.Random rng n]
  (let [pick (fn [xs] (nth xs (.nextInt rng (count xs))))
        whose #(if (zero? (.nextInt rng 6)) other-drain drain)]
    (into (vec born)
          (repeatedly n (fn []
                          (let [s (pick slices)]
                            (case (int (.nextInt rng 9))
                              (0 1 2 3) (clears (whose) s)
                              (4 5 6 7) (returns (whose) s)
                              8         (if (zero? (.nextInt rng 8)) (discard drain) (append s :scratch {})))))))))

(defn run
  "Every case, then seeds 1..`seeds` of `n` generated commands. :ok when each case leaves its slice
   where it owes and refuses nothing, both sides agree after every commit, and the generated
   histories met a return that withdrew a clearance and a clearance after one."
  [{:keys [seeds n] :or {seeds 8 n 40}}]
  (let [stated (into (sorted-map)
                     (for [[what [more owed]] cases
                           :let [{:keys [positions failed refused]} (step-history (concat born more))
                                 is (positions a)]]
                       [what (cond-> {:owed owed :answered is
                                      :ok (and (= owed is) (zero? refused) (empty? failed))}
                               (seq failed) (assoc :failed (vec (take 3 failed)))
                               (pos? refused) (assoc :refused refused))]))
        generated (vec (for [seed (range 1 (inc seeds))]
                         (assoc (step-history (a-history (java.util.Random. seed) n)) :seed seed)))
        met (into #{} (mapcat :met) generated)]
    {:ok (and (every? (comp :ok val) stated) (every? (comp empty? :failed) generated)
              (every? met [:returned :cleared-again]))
     :cases stated :seeds seeds :n n :met met
     :commits (reduce + (map :commits generated)) :refused (reduce + (map :refused generated))
     :failed (vec (take 5 (mapcat #(map (fn [f] (assoc f :seed (:seed %))) (:failed %)) generated)))}))
