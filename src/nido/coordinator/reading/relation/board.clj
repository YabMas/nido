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
   ledger cannot say (:unreadable), with the card the core's ask makes all the same (`board/unread-gate`)
   as :gate."
  [{k :ws} {:keys [rec sessions core ix pipeline standing progress open-slices held place]}]
  (when-let [{:keys [identity]} (workstream/only rec)]
    (let [[project ws-id] (workstream/split-key k)
          ledger   (workstream/ledger-of k ix)
          sessions (:sessions (workstream/only sessions))
          {:keys [core settled]} (workstream/only core)
          state    (:state core)
          designs  (standings standing)
          placed   (workstream/only pipeline)
          in       {:project      project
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
                    :claim-landing #(board/claim-on-main (:claim-on-main state) %)
                    :open-slice?  (boolean (seq open-slices))
                    :claim        (claim-of state (:progress (workstream/only progress)))
                    :queued       (some-> (:queued-landing state)
                                          (merge (select-keys (workstream/only place) [:position :of])))
                    :held-start?  (boolean (seq held))}
          {:keys [ok unreadable]} (workstream/answered #(board/entry in))
          gate     (when unreadable (board/unread-gate in))]
      [(cond-> {:ws k}
         ok         (assoc :entry (assoc (select-keys ok [:row :settled? :gate :wind])
                                         :sessions (into #{} (map :name) sessions)
                                         :at-rest? (or (:settled? ok) (:finished? ok))))
         unreadable (assoc :unreadable unreadable)
         gate       (assoc :gate gate))])))

;; ── what is read of the rows ─────────────────────────────────────────────────

(defn ^{:malli/schema [:=> [:cat :map] :boolean]} shown?
  "`:board`: whether a board row is one of the board's: of every stage but :done, a dismissed one and one
   settled between phases among them. One whose ledger cannot say is."
  [{:keys [entry]}]
  (not= :done (get-in entry [:row :stage])))

(defn ^{:malli/schema [:=> [:cat :map :map] [:sequential :map]]} workers
  "`:finished-worker`: each session of a finished workstream, by its project and its name."
  [{k :ws} {:keys [row]}]
  (let [{:keys [project workers]} (get-in (workstream/only row) [:entry :wind])]
    (for [w (distinct workers)] {:ws k :project project :worker w})))

(defn ^{:malli/schema [:=> [:cat :map :map] [:sequential :map]]} winding-down
  "`:winding-down`: a finished workstream's row of the winding-down band, while a session of it is up
   (`board/still-live`)."
  [{k :ws} {:keys [row live]}]
  (when-let [wind (get-in (workstream/only row) [:entry :wind])]
    (when-let [w (board/still-live wind (into #{} (map :worker) (vals live)))]
      [{:ws k :project (:project wind) :wind w}])))
