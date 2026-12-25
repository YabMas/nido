(ns nido.proto.readings.clear-props
  "Where a slice stands on its recipe, as the engine's `:slice-position` holds it over the relations
   its drain is joined by, against the work plane's `drain/slice-position` over the store: histories
   of what a drain says of its slices — clearances and returns, moves, its mode, its landing
   requests — and of what the slices' own ledgers do — reviews, closes, reopenings — are walked one
   commit at a time (`histories/walk`), and after each every slice's position is compared, with each
   drain's position and mode.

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
(defn- moves [instance from to] (append drain :moved (cond-> {:instance instance :to to :by :coordinator} from (assoc :from from))))
(defn- requests [slice] (append drain :landing-granted {:slice (id-of slice) :by :nido}))
(defn- autonomous [] (append drain :autonomy-granted {:claim 2 :recipe 3 :by :person}))
(defn- supervised [] (append drain :autonomy-revoked {:by :person}))
(defn- reviewed [slice plan instances]
  [slice {:command :append-entry :kind :review
          :entry {:format :fabric-review :status :converged :base "main" :rounds 1 :at-stake [] :live []
                  :unaccounted [] :agent [] :fixer [] :person [] :judged 0 :dropped 0
                  :batch {:plan plan :instances instances}}}])
(defn- lands [slice] (append slice :closed {:outcome :done :by :nido}))
(defn- closes [slice outcome] (append slice :closed {:outcome outcome :by :nido}))
(defn- reopens [slice] (append slice :reopened {:stage :in-progress :by :nido}))
(defn- core-closes [slice] [slice {:command :close-workstream}])
(defn- granted [slice]
  [[slice {:command :open-unit :unit "u" :project "p" :goal "g"}]
   [slice {:command :give-grant :grant :merge :by "person"}]])

(def ^:private born
  "Two drains, the person's to land from, each with an approved claim (entry 2) and a recipe (3), and
   two slices of the first: `b` from plan 4, whose batch is x, and `a` from plan 5, whose batch is y
   and z and which rests on 4."
  (concat (mapcat (fn [d] [(create d)
                           (append d :drain {:established-by {:ws-id "ws-20260101-e00001"} :by :person})
                           (append d :claim-approved {:design 1 :by :person})
                           (append d :recipe {:proposal 1 :by :person
                                              :recipe {:steps ["s"] :ready-gates ["g"] :standing-orders []
                                                       :counter {:command "c"}}})])
                  [drain other-drain])
          [(append drain :slice-planned {:instances ["g@x"] :rests-on [] :start :on-top :census 1 :by :coordinator})
           (append drain :slice-planned {:instances ["g@y" "g@z"] :rests-on [4] :start :on-top :census 1 :by :coordinator})
           (append drain :slice-started {:plan 4 :ws-id (id-of b) :by :nido})
           (append drain :slice-started {:plan 5 :ws-id (id-of a) :by :nido})]
          (mapcat (fn [[s plan]] [(create s) (append s :slice {:drain (id-of drain) :recipe 3 :plan plan :by :nido})])
                  [[a 5] [b 4]])))

(def ^:private passes (reviewed a 5 ["g@y" "g@z"]))

(def cases
  "What is done after `born`, and the position it leaves slice `a` at."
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
   "cleared, its drain discarded"                    [[(clears a) (discard drain)] :slice-started]

   "reviewed"                                        [[passes] :slice-reviewed]
   "reviewed, an instance moved off and back"        [[passes (moves "g@y" 5 :out) (moves "g@y" nil {:plan 5})] :slice-reviewed]
   "reviewed for less than its batch"                [[(reviewed a 5 ["g@y"])] :slice-started]
   "reviewed for less, the rest moved off"           [[(reviewed a 5 ["g@y"]) (moves "g@z" 5 :out)] :slice-reviewed]
   "reviewed for less, the rest moved off and back"
   [[(reviewed a 5 ["g@y"]) (moves "g@z" 5 :out) (moves "g@z" nil {:plan 5})] :slice-started]
   "cleared on an autonomous drain, what it rests on not landed"
   [[passes (clears a) (autonomous)] :slice-cleared]
   "cleared on an autonomous drain, what it rests on landed"
   [[passes (clears a) (autonomous) (lands b)] :slice-autonomous]
   "the same, the drain supervised again"
   [[passes (clears a) (autonomous) (lands b) (supervised)] :slice-cleared]
   "the same, its landing requested three times"
   [[passes (clears a) (autonomous) (lands b) (requests a) (requests a) (requests a)] :slice-cleared]
   "its landing granted"                             [(vec (granted a)) :slice-landing]

   "closed, then cleared"                            [[(closes a :dropped) (clears a)] :slice-closed]
   "landed, its drain made autonomous after"         [[passes (clears a) (lands b) (lands a) (autonomous)] :slice-closed]
   "closed with its landing granted"                 [(conj (vec (granted a)) (closes a :done)) :slice-closed]
   "closed, its drain discarded"                     [[(closes a :done) (discard drain)] :slice-closed]
   "closed, cleared, opened again"                   [[(closes a :dropped) (clears a) (reopens a)] :slice-cleared]
   "closed, opened again, then cleared"              [[(closes a :dropped) (reopens a) (clears a)] :slice-cleared]
   "closed, opened again, closed again, returned"
   [[(clears a) (closes a :dropped) (reopens a) (closes a :dropped) (returns a)] :slice-closed]
   "closed :between-phases, then cleared"            [[(closes a :between-phases) (clears a)] :slice-cleared]
   "closed by the core alone, then cleared"          [[(core-closes a) (clears a)] :slice-cleared]
   "closed by the core, then on its ledger"          [[(core-closes a) (clears a) (closes a :done)] :slice-closed]})

;; ── a history, compared ──────────────────────────────────────────────────────

(defn step-history
  "`history` walked: :positions each slice's as the engine holds it at the end, :failed each slice
   and drain the engine and the work plane's function read otherwise after a commit, :met what the walk passed through —
   a return that withdrew a clearance (:returned), a clearance standing after one
   (:cleared-again), a slice opened again (:reopened) and each position a slice was left at. A read one of these readings makes that no relation declares fails it too."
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
                     (update :met into (concat (when (seq lost) [:returned]) (when (seq again) [:cleared-again])
                                                (when (seq (turned :slice-closed (now (first command)))) [:reopened])
                                                (vals now)))
                     (update :failed into
                             (for [[k reading] (concat (for [s slices] [s :slice-position])
                                                       (for [d [drain other-drain] r [:drain-position :drain-mode]] [d r]))
                                   :let [is (get-in mine [k reading])
                                         today (get-in (oracle/readings store answer k) [:readings reading])]
                                   :when (not= is today)]
                               {:after n :command command :ws k :reading reading :engine is :today today}))))))
        undeclared (filterv #(#{:slice-position :drain-position :drain-mode} (first %)) (:undeclared out))]
    (cond-> out (seq undeclared) (update :failed conj {:undeclared undeclared}))))

;; ── generated histories ──────────────────────────────────────────────────────

(defn- a-history
  "A history of `n` commands over the drains and slices, mostly of the slices' own drain."
  [^java.util.Random rng n]
  (let [pick (fn [xs] (nth xs (.nextInt rng (count xs))))
        whose #(if (zero? (.nextInt rng 6)) other-drain drain)]
    (into (vec born)
          (repeatedly n (fn []
                          (let [s (pick slices)
                                [plan batch] (if (= s a) [5 ["g@y" "g@z"]] [4 ["g@x"]])]
                            (case (int (.nextInt rng 16))
                              (0 1 2)  (clears (whose) s)
                              (3 4)    (returns (whose) s)
                              (5 6)    (reviewed s plan (pick [batch batch (subvec batch 0 1)]))
                              7        (moves (pick batch) plan :out)
                              8        (moves (pick batch) nil {:plan plan})
                              (9 10)   (autonomous)
                              11       (supervised)
                              12       (closes s (pick [:done :done :dropped :between-phases]))
                              (13 14)  (reopens s)
                              15       (case (int (.nextInt rng 4))
                                         0 (requests s)
                                         1 (core-closes s)
                                         2 (if (zero? (.nextInt rng 8)) (discard drain) (append s :scratch {}))
                                         3 (append s :implementation-completed {:summary "s" :artifacts []})))))))))

(defn run
  "Every case, then seeds 1..`seeds` of `n` generated commands. :ok when each case leaves its slice
   where it owes and refuses nothing, both sides agree after every commit, and the generated
   histories met a return that withdrew a clearance, a clearance after one, a slice opened again and
   the positions they can leave one at."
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
              (every? met [:returned :cleared-again :reopened :slice-closed :slice-autonomous :slice-cleared
                          :slice-reviewed :slice-implemented :slice-started]))
     :cases stated :seeds seeds :n n :met met
     :commits (reduce + (map :commits generated)) :refused (reduce + (map :refused generated))
     :failed (vec (take 5 (mapcat #(map (fn [f] (assoc f :seed (:seed %))) (:failed %)) generated)))}))
