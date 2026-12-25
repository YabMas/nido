(ns nido.coordinator.reading.relation.board
  "A workstream's status and its board row, kept by relations.

   HIDES which rows make up what the pipeline's status and the board's row are asked over.

   Each public function is one relation's, by the name its docstring opens with; `nido.core.derived`
   declares them. The readings are `reading.pipeline`'s and `reading.board`'s."
  (:require
   [nido.coordinator.reading.board :as board]
   [nido.coordinator.reading.pipeline :as pipeline]
   [nido.coordinator.reading.relation.workstream :as workstream]
   [nido.coordinator.reading.standing :as standing]))

(defn- standings
  "The standing of each design of the current generation, by its seq, of the :standing rows `rows`."
  [rows]
  (into {} (map (juxt :design-seq :standing)) (vals rows)))

(defn ^{:malli/schema [:=> [:cat :map :map] [:sequential :map]]} status
  "`:pipeline`: the workstream's :status (`pipeline/status`), or why its ledger cannot say
   (:unreadable)."
  [{k :ws} {:keys [live ix sessions standing binding slice-pos drain-pos]}]
  (when (seq live)
    (let [{:keys [ok unreadable]}
          (workstream/answered
           #(pipeline/status (workstream/ledger-of k ix)
                             {:binding         (some-> (workstream/only binding) (select-keys [:qa :landing]))
                              :standings       (standings standing)
                              :recipe-position (or (workstream/only drain-pos) (workstream/only slice-pos))
                              :sessions        (mapv :name (:sessions (workstream/only sessions)))}))]
      [(cond-> {:ws k} ok (assoc :status ok) unreadable (assoc :unreadable unreadable))])))

(defn- claim-of
  "The review claim of the core state `state` as the board reads it, naming the run that holds it as
   :run-id, with that run's `progress` where it wrote some."
  [state progress]
  (when-let [c (:review-claim state)]
    (cond-> (-> c (dissoc :loop) (assoc :run-id (:loop c)))
      progress (assoc :progress progress))))

(defn ^{:malli/schema [:=> [:cat :map :map] [:sequential :map]]} row
  "`:board-row`: the workstream's board row, whole (`board/entry`), as :entry — the row, whether it is
   settled, its card, its winding-down row, its sessions' names, and whether it is at rest — or why its
   ledger cannot say (:unreadable).

   No relation holds two of the reading's inputs yet, and they are handed as not known: a queued change
   carries no place in the queue, and no failed start reads as held on a nido defect."
  [{k :ws} {:keys [rec sessions core ix pipeline standing progress open-slices]}]
  (when-let [{:keys [identity]} (workstream/only rec)]
    (let [[project ws-id] (workstream/split-key k)
          ledger   (workstream/ledger-of k ix)
          sessions (:sessions (workstream/only sessions))
          {:keys [core settled]} (workstream/only core)
          state    (:state core)
          designs  (standings standing)
          placed   (workstream/only pipeline)
          {:keys [ok unreadable]}
          (workstream/answered
           #(board/entry
             {:project      project
              :record       (assoc identity :id ws-id :entries (:entries ledger))
              :ledger       ledger
              :sessions     sessions
              :core         core
              :core-settled settled
              :status       (delay (if-let [why (:unreadable placed)]
                                     (throw (ex-info (:message why) why))
                                     (:status placed)))
              ;; a design of an earlier generation has no row, and is weighed over the ledger
              :standing-of  (fn [design] (or (get designs (:seq design)) (standing/of-design ledger design)))
              :open-slice?  (boolean (seq open-slices))
              :claim        (claim-of state (:progress (workstream/only progress)))
              :queued       (:queued-landing state)
              :held-start?  false}))]
      [(cond-> {:ws k}
         ok         (assoc :entry (assoc (select-keys ok [:row :settled? :gate :wind])
                                         :sessions (into #{} (map :name) sessions)
                                         :at-rest? (or (:settled? ok) (:finished? ok))))
         unreadable (assoc :unreadable unreadable))])))
