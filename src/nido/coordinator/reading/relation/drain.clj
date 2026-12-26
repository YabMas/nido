(ns nido.coordinator.reading.relation.drain
  "Where a drain and its slices stand, kept by relations: what a drain's ledger says is held by the slice
   it is about, so an entry on a drain reaches the slices it concerns and no other, and nothing a slice
   its own ledger closed.

   HIDES what of a drain's ledger concerns one slice.

   Each public function is one relation's, by the name its docstring opens with; `nido.core.derived`
   declares them. The readings are `reading.drain`'s."
  (:require
   [nido.coordinator.reading.drain :as drain]
   [nido.coordinator.reading.phase :as phase]
   [nido.coordinator.reading.relation.workstream :as workstream]
   [nido.coordinator.reading.standing :as standing]))

;; ── the entries, by what they say ────────────────────────────────────────────

(def ^:private mode-kinds
  "What a drain's mode is read from (`drain/autonomy`)."
  #{:autonomy-granted :autonomy-revoked :claim-approved :recipe})

(def ^:private kinds
  (into mode-kinds [:slice :slice-cleared :slice-returned :landing-granted :slice-started :slice-planned :moved]))

(defn ^{:malli/schema [:=> [:cat :map] :boolean]} drain-entry?
  "`:drain-entries`: whether an entry says something of a drain or a slice that the others here read."
  [row]
  (contains? kinds (:kind row)))

(defn ^{:malli/schema [:=> [:cat :map] :boolean]} birth? "`:slice-births`." [row] (= :slice (:kind row)))
(defn ^{:malli/schema [:=> [:cat :map] :boolean]} clearance? "`:clearances`." [row] (= :slice-cleared (:kind row)))
(defn ^{:malli/schema [:=> [:cat :map] :boolean]} return? "`:slice-returns`." [row] (= :slice-returned (:kind row)))
(defn ^{:malli/schema [:=> [:cat :map] :boolean]} request? "`:landing-requests`." [row] (= :landing-granted (:kind row)))
(defn ^{:malli/schema [:=> [:cat :map] :boolean]} mode? "`:mode-entries`." [row] (contains? mode-kinds (:kind row)))
(defn ^{:malli/schema [:=> [:cat :map] :boolean]} start? "`:slice-starts`." [row] (= :slice-started (:kind row)))
(defn ^{:malli/schema [:=> [:cat :map] :boolean]} plan? "`:slice-plans`." [row] (= :slice-planned (:kind row)))
(defn ^{:malli/schema [:=> [:cat :map] :boolean]} move? "`:batch-moves`." [row] (= :moved (:kind row)))

(def ^:private landing-kinds
  "What says whether a workstream landed (`drain/landed?`): its merges, what closed or opened it, and
   the design whose plan they are read against."
  (into #{:merged :phase-gate :design :generation} standing/closure-kinds))

(defn ^{:malli/schema [:=> [:cat :map] :boolean]} landing-entry? "`:landing-entries`." [row] (contains? landing-kinds (:kind row)))

;; ── what a drain says, by the slice or the plan it is about ──────────────────

(defn ^{:malli/schema [:=> [:cat :map :map] [:sequential :map]]} slice-of
  "`:slice-of`: a slice's drain and the plan it was started from, from its own birth."
  [{k :ws} {:keys [live births]}]
  (when (seq live)
    (when-let [b (first (workstream/entries-of births))]
      (when (:drain b)
        [{:ws k :drain (workstream/sibling k (:drain b)) :plan (:plan b)}]))))

(defn ^{:malli/schema [:=> [:cat :map :map] [:sequential :map]]} cleared
  "`:cleared`: each clearance a drain gave a slice that still stands (`drain/cleared?`): newer than its
   last return of that slice."
  [{k :ws} {:keys [live e returns]}]
  (when (seq live)
    (let [returned (into {} (map (juxt :slice :seq)) (workstream/entries-of returns))]
      (for [c (workstream/entries-of e)
            :when (and (:slice c) (> (:seq c) (get returned (:slice c) 0)))]
        {:ws k :seq (:seq c) :at (:at c) :slice (workstream/sibling k (:slice c))}))))

(defn ^{:malli/schema [:=> [:cat :map :map] [:sequential :map]]} requests
  "`:landing-request`: each landing nido requested of a slice on its drain."
  [{k :ws} {:keys [live e]}]
  (when (seq live)
    (for [c (workstream/entries-of e) :when (:slice c)]
      {:ws k :seq (:seq c) :at (:at c) :slice (workstream/sibling k (:slice c))})))

(defn ^{:malli/schema [:=> [:cat :map :map] [:sequential :map]]} roster
  "`:roster`: each slice a drain started, with the plan it started it from."
  [{k :ws} {:keys [live e]}]
  (when (seq live)
    (for [c (workstream/entries-of e) :when (:ws-id c)]
      {:ws k :seq (:seq c) :roster-slice (workstream/sibling k (:ws-id c)) :roster-plan (:plan c)})))

(defn ^{:malli/schema [:=> [:cat :map :map] [:sequential :map]]} plans
  "`:slice-plan`: each plan on a drain, the plans it rests on and the instances it was planned with."
  [{k :ws} {:keys [live e]}]
  (when (seq live)
    (for [c (workstream/entries-of e)]
      {:ws k :planned (:seq c) :rests-on (vec (:rests-on c)) :instances (vec (:instances c))})))

(defn ^{:malli/schema [:=> [:cat :map :map] [:sequential :map]]} moves
  "`:batch-move`: each instance a drain moved off one plan, and where to."
  [{k :ws} {:keys [live e]}]
  (when (seq live)
    (for [c (workstream/entries-of e)]
      {:ws k :seq (:seq c) :instance (:instance c) :from (:from c) :to (:to c)})))

(defn ^{:malli/schema [:=> [:cat :map :map] [:sequential :map]]} mode
  "`:drain-mode`: the workstream's mode (`drain/autonomy`), one row for every workstream, so a slice's
   drain can be read exactly when its row is there."
  [{k :ws} {:keys [live e]}]
  (when (seq live)
    [(assoc (drain/autonomy (workstream/ledger-of k e)) :ws k)]))

;; ── how a slice ended ────────────────────────────────────────────────────────

(defn ^{:malli/schema [:=> [:cat :map :map] [:sequential :map]]} landed
  "`:landed`: that the workstream stands landed, its last phase included (`drain/landed?`)."
  [{k :ws} {:keys [live entries]}]
  (when (and (seq live) (drain/landed? (workstream/ledger-of k entries)))
    [{:ws k}]))

(defn- for-good?
  "Whether the :ws-closure rows `closure` close a workstream for good: not :between-phases, which its
   drain still counts open."
  [closure]
  (let [c (:closure (workstream/only closure))]
    (boolean (and c (not= :between-phases (:outcome c))))))

(defn ^{:malli/schema [:=> [:cat :map :map] [:sequential :map]]} shut
  "`:slice-shut`: that the workstream is closed to the drain that started it: by its ledger for good, or
   by the core, whatever its ledger says and whether or not it still reads as a workstream."
  [{k :ws} {:keys [closure closed]}]
  (when (or (seq closed) (for-good? closure))
    [{:ws k}]))

(defn ^{:malli/schema [:=> [:cat :map :map] [:sequential :map]]} closed
  "`:slice-closed`: that the workstream's own ledger closed it for good (`drain/slice-closed?`): nothing
   on its drain moves it any more."
  [{k :ws} {:keys [closure]}]
  (when (for-good? closure)
    [{:ws k}]))

;; ── where each stands ────────────────────────────────────────────────────────

(defn ^{:malli/schema [:=> [:cat :map :map] [:sequential :map]]} slice-position
  "`:slice-position`: where a slice stands on its recipe (`drain/slice-position`), over its own ledger,
   its units and what the relations hold of what its own drain says of it (`drain/said-of`): another
   drain's word says nothing of it. The relations joined from the drain hold no row for a slice its own
   ledger closed, whose position asks none of them. A clearance or a request counts for the phase it was
   made in."
  [{k :ws} {:keys [live ix units of mode cleared requests rests moves siblings]}]
  (when (and (seq live) (seq of))
    (let [m    (workstream/only mode)
          here (let [opened (phase/opened-at (vals ix))]
                 (fn [rows] (filter #(phase/made-since? opened %) (vals rows))))
          plan (some-> (workstream/only rests) (as-> r (assoc r :seq (:plan r))))]
      [{:ws k
        :position (drain/slice-position
                   (workstream/ledger-of k ix)
                   {:units (:units (workstream/only units))
                    :drain (when m
                             {:cleared?    (boolean (seq (here cleared)))
                              :autonomous? (= :autonomous (:mode m))
                              :requests    (count (here requests))
                              :batch       (some-> plan (drain/batch-held (sort-by :seq (vals moves))))
                              :unlanded    (drain/rests-unlanded plan (into #{} (map :roster-plan) (vals siblings)))})})}])))

(defn ^{:malli/schema [:=> [:cat :map :map] [:sequential :map]]} drain-position
  "`:drain-position`: what places a drain on its recipe (`drain/drain-placement`), its ledger's alone."
  [{k :ws} {:keys [live ix]}]
  (let [ledger (workstream/ledger-of k ix)]
    (when (and (seq live) (standing/drain? ledger))
      [(assoc (drain/drain-placement ledger) :ws k)])))
