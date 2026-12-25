(ns nido.coordinator.reading.relation.gate
  "What needs the person, project by project, kept by relations: the scheduled triggers that are red, the
   cards of a project, and how many there are of each kind.

   HIDES how a trigger's newest finished run is found among all its runs, and that a project's cards come
   from its workstreams' rows and its triggers both.

   The rules are `reading.schedule`'s and `reading.card`'s. Each public function is one relation's, by the
   name its docstring opens with; `nido.core.derived` declares them. Pure over the rows they are handed."
  (:require
   [nido.coordinator.reading.card :as card]
   [nido.coordinator.reading.relation.workstream :as workstream]
   [nido.coordinator.reading.schedule :as schedule]))

;; ── the scheduled triggers that are red ──────────────────────────────────────

(defn ^{:malli/schema [:=> [:cat [:maybe :map] :map] :map]} triggers-add
  "`:triggers`'s add: the trigger set last recorded of a project, handed in the order they were."
  [_ r]
  r)

(defn ^{:malli/schema [:=> [:cat [:maybe :map] :any] [:maybe :map]]} triggers-extract
  "`:triggers`'s extract: a project's trigger set. A project with no row has none recorded."
  [acc [project]]
  (when acc {:project project :triggers (:triggers acc)}))

(defn ^{:malli/schema [:=> [:cat :map :map] [:sequential :map]]} scheduled
  "`:scheduled-trigger`: each trigger of a project a schedule fires, with its place among them."
  [{:keys [project]} {:keys [triggers]}]
  (->> (:triggers (workstream/only triggers))
       (filter :schedule)
       (map-indexed (fn [n t] {:project project :trigger (name (:name t)) :name (:name t) :nth n}))
       (reduce (fn [m row] (if (contains? m (:trigger row)) m (assoc m (:trigger row) row))) {})
       vals))

(defn ^{:malli/schema [:=> [:cat :map :map] [:sequential :map]]} trigger-run
  "`:trigger-run`: a run that finished, by the trigger that fired it, as `schedule/run-of` names it."
  [{k :ws} {:keys [run]}]
  (for [{:keys [project run]} (vals run)]
    {:ws k :project project :trigger (str (get-in run [:run :trigger]))
     :fired-at (str (get-in run [:run :fired-at])) :run (schedule/run-of run)}))

(defn ^{:malli/schema [:=> [:cat :map] :any]} fired-order
  "`:trigger-standing`'s order: when a run fired."
  [r]
  (:fired-at r))

(defn ^{:malli/schema [:=> [:cat :any :map :map] :map]} standing-of
  "`:trigger-standing`'s add and retract: of a trigger's finished runs `rows`, in order, the newest, and
   the newest before it that completed."
  [_ _ rows]
  (let [[newest & older] (map (comp :run val) (rseq rows))]
    {:newest newest :green (first (filter #(= :done (:status %)) older))}))

(defn ^{:malli/schema [:=> [:cat :any :any] [:maybe :map]]} standing-extract
  "`:trigger-standing`'s extract."
  [{:keys [newest green]} [project trigger]]
  (when newest {:project project :trigger trigger :newest newest :green green}))

(defn ^{:malli/schema [:=> [:cat :map :map] [:sequential :map]]} red
  "`:red-schedule`: a scheduled trigger that is red (`schedule/red-trigger`), with its place among its
   project's."
  [gkey {:keys [scheduled standing]}]
  (when-let [{:keys [name nth]} (workstream/only scheduled)]
    (let [{:keys [newest green]} (workstream/only standing)]
      (when-let [r (schedule/red-trigger (:project gkey) name (filterv some? [newest green]))]
        [(assoc gkey :nth nth :red r)]))))

;; ── the cards ────────────────────────────────────────────────────────────────

(defn ^{:malli/schema [:=> [:cat :map :map] [:sequential :map]]} of-workstream
  "`:ws-gate`: the card a workstream's row puts on Needs you, or the one its ask makes where its ledger
   cannot be read. One the core's ask makes stands at the gate, whatever stage its row is at."
  [{k :ws} {:keys [row]}]
  (when-let [gate (let [r (workstream/only row)] (or (get-in r [:entry :gate]) (:gate r)))]
    [{:ws k :project (name (first (workstream/split-key k)))
      :gate (cond-> gate (:core-ask gate) (assoc :stage :awaiting-gate))}]))

(defn ^{:malli/schema [:=> [:cat :map :map] [:sequential :map]]} of-project
  "`:project-gate`: every card of a project, its workstreams' and one of each red scheduled trigger
   (`card/red-schedule-gate`), by what it is about and with the kind it is counted under
   (`card/needs-kind`)."
  [{:keys [project]} {:keys [ws red]}]
  (for [g (concat (map :gate (vals ws)) (map (comp card/red-schedule-gate :red) (vals red)))]
    {:project project :about (:ws-id g) :kind (card/needs-kind g) :gate g}))
