(ns nido.core.mains
  "The newest main of each project, and the rebases its open units owe onto it, kept by relations: a main
   that moves reaches the open units of its project and nothing else.

   HIDES that a main is noted on every workstream it moves under, and which note is the project's.

   Each public function is one relation's, by the name its docstring opens with. Pure."
  (:require [nido.core.domain :as d]))

(defn ^{:malli/schema [:=> [:cat [:maybe :map] :map] :map]} main-add
  "`:project-main`'s add: the main last observed of a project; of two observed at once, the first
   noted."
  [acc r]
  (if (or (nil? acc) (> (:observed-at r) (:observed-at acc))) r acc))

(defn ^{:malli/schema [:=> [:cat :map] :any]} main-order
  "`:project-main`'s order: that the notes were recorded in."
  [r]
  [(:tx r) (:i r)])

(defn ^{:malli/schema [:=> [:cat [:maybe :map] :any] [:maybe :map]]} main-extract
  "`:project-main`'s extract."
  [acc [project]]
  (when acc {:project project :commit (:commit acc) :observed-at (:observed-at acc)}))

(defn ^{:malli/schema [:=> [:cat :map :map] [:sequential :map]]} open-units
  "`:open-unit`: each open unit of a workstream, with what `d/rebases-owed` reads of it and of its
   workstream, and whether that workstream is closed."
  [{k :ws} {:keys [core]}]
  (let [st (get-in (first (vals core)) [:core :state])]
    (for [u (vals (:units st)) :when (= :open (:status u))]
      {:ws k :unit (:id u) :project (:project u) :status (:status u) :base (:base u)
       :rebase (select-keys (:rebase u) [:onto :handed-over]) :rebase-failed (:rebase-failed u)
       :queued-landing (:queued-landing st) :closed (boolean (:closed? st))})))

(defn ^{:malli/schema [:=> [:cat :map :map] [:sequential :map]]} cold
  "`:units-cold`: that no main moving reaches a workstream's units, it being closed."
  [gkey {:keys [units]}]
  (when (some :closed (vals units)) [(select-keys gkey [:ws :project])]))

(defn ^{:malli/schema [:=> [:cat :map :map] [:sequential :map]]} owed
  "`:rebases-owed`: the open units of a workstream that owe a rebase onto their project's newest main,
   and who owes each (`d/rebases-owed`): the main the project's, whichever this workstream was last
   told of."
  [{k :ws p :project} {:keys [units main]}]
  (when-let [onto (:commit (first (vals main)))]
    (for [o (d/rebases-owed {:units (into {} (map (fn [u] [(:unit u) (assoc u :id (:unit u))])) (vals units))
                             :mains {p {:commit onto}}
                             :queued-landing (:queued-landing (first (vals units)))})]
      (assoc o :ws k))))
