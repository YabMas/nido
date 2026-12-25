(ns nido.proto.readings.deep
  "The R2 bench vocabulary, as R3 reshaped it: the deep per-workstream readings — standing per
   (ws, design-seq), `pipeline/of` and `pipeline/status`, and the board row — declared beside the
   R1 slice (`nido.proto.readings.vocab`) as group functions.

   Standing and the position are the pure readings themselves (`nido.coordinator.reading.standing`,
   `.pipeline`), handed what their relations hold (L3 layers 3 and 5). The board row is today's
   function, run inside its group (`nido.proto.readings.group`): the one definition of the reading,
   handed only what the declaration names —
   - its workstream's identity and the part of its state the readings read (`:ws-state`'s :record
     and :core aspects), its ledger (`:ledger-index`), and each entry's content by digest;
   - the R1 cells and the standing rows, which answer the functions that would derive them again
     (`group/run`'s overrides): `standing/of-design` from `:standing`, `ws/closure` and
     `ws/activation` from `:ws-status`, `pipeline/owed-blocker` from `:owed-blocker`,
     `ws/unspent-grants` from `:unspent-grants`, and the board row's `pipeline/status` from
     `:pipeline`;
   - the recipe the workstream runs, bound when it opened, again at each activation, or by the
     backfill (`:binding`, over the writer's `:recipe-bound` facts), which answers
     `ws/recipe-binding` — and so R2's registry broadcast (`:declared`) is gone;
   - the cross-workstream readings R3 declares (`nido.proto.readings.across`): a drain's or a
     slice's position (`:drain-position`, `:slice-position`), a drain's open slices
     (`:open-slice`) and the claim's loop progress (`:claim-progress`), which answer
     `drain/drain-placement`, `drain/slice-position`, `work/open-slice?` and the activity reading's
     progress;
   - the discard rule (`:ws-live`): a stream that does not read as a workstream answers nothing,
     as `ws/read-ws` answers nil for it.
   Every other read is undeclared: recorded and answered as nothing. The oracle answers it from
   the whole store, so an undeclared read that matters is a disagreement.

   Standing is keyed by what `of-design` reads (L3 layer 4): an approval, a verdict or a clearance
   repairs the design it cites, a retraction the designs resting on what it retracts, a merge none
   written before it, and a re-survey or a restated goal the designs on its chain — which it does
   change, since each names the newest of that chain. The pipeline reads the units' sessions
   (`:ws-sessions`), not the core with its Jobs, so a Job's step repairs no placement; and the
   registry is read as each workstream's binding."
  (:require [nido.coordinator.lane.pipeline :as pl]
            [nido.coordinator.reading.board :as board]
            [nido.coordinator.reading.card :as card]
            [nido.coordinator.reading.ledger :as ledger]
            [nido.coordinator.reading.pipeline :as pipeline]
            [nido.coordinator.reading.standing :as reading]
            [nido.coordinator.record.records :as records]
            [nido.coordinator.record.standing :as st]
            [nido.coordinator.record.workstream :as ws]
            [nido.coordinator.record.drain :as dr]
            [nido.core.answers :as answers]
            [nido.coordinator.report.model :as model]
            [nido.coordinator.view.activity :as act]
            [nido.coordinator.work :as work]
            [nido.proto.readings.group :as group]
            [nido.proto.readings.vocab :as rv]))

;; ── the group's workstream ───────────────────────────────────────────────────

(defn split-key
  "`<project>/<ws-id>` as [project-keyword ws-id]."
  [k]
  (let [i (.indexOf ^String k "/")] [(keyword (subs k 0 i)) (subs k (inc i))]))

(defn workstream-of
  "The group's workstream as its slices give it, or nil when the discard rule reads it as none
   (`live` holds no row): {:key :project :id :state :digests :whole}. :state is the core state the
   readings read — the :core aspect (`rec`ord and `core` are `:ws-state`'s :record and :core
   rows) with the identity and the ledger — :digests each entry's content digest by seq, :whole
   the record `ws/read-ws` answers."
  [k live rec core ix]
  (let [rec (first (vals rec))]
    (when (and (seq live) rec)
      (let [rows (sort-by :seq (vals ix))
            ledger (mapv #(dissoc % :ws :content-digest) rows)
            [project id] (split-key k)]
        {:key k :project project :id id
         :state (assoc (:state (first (vals core))) :identity (:identity rec) :ledger ledger)
         :digests (into {} (map (juxt :seq :content-digest)) rows)
         :whole (assoc (:identity rec) :id id :entries ledger)}))))

(defn- whole?
  "Whether record `w` is the group's whole workstream, not a span of it."
  [g w]
  (and (= (:id g) (:id w)) (= (:entries g) (:entries w))))

(defn- binding-of
  "`ws/recipe-binding` answered from the workstream's binding row (`:binding`): what was bound for
   it, or nil for a workstream bound to nothing, as it answers."
  [binding]
  (some-> (first (vals binding)) (select-keys [:qa :landing])))

(defn- cell-overrides
  "The functions today's readings call that a declared cell answers, for group workstream `g`:
   {var f}, each answering from the cell for `g`'s workstream and as before for any other."
  [g {:keys [standing status owed grants binding slice-pos drain-pos]}]
  (let [designs (into {} (map (fn [r] [(:design-seq r) (:standing r)])) (vals standing))
        s (first (vals status))
        whole {:id (:id g) :entries (get-in g [:whole :entries])}
        of-design @#'st/of-design
        closure @#'ws/closure
        activation @#'ws/activation
        owed-blocker @#'pl/owed-blocker
        unspent @#'ws/unspent-grants
        mine? (fn [p id] (and (= (name p) (name (:project g))) (= id (:id g))))]
    (cond-> {#'ws/recipe-binding (let [orig @#'ws/recipe-binding b (binding-of binding)]
                                   (fn [p id] (if (mine? p id) b (orig p id))))
             ;; a drain's and a slice's positions, from the relations R3 declares across groups
             #'dr/slice-position (let [orig @#'dr/slice-position]
                                   (fn [p w] (if (= (:id w) (:id g)) (:position (first (vals slice-pos))) (orig p w))))
             #'dr/drain-placement (let [orig @#'dr/drain-placement]
                                    (fn [w] (if (= (:id w) (:id g)) (dissoc (first (vals drain-pos)) :ws) (orig w))))}
      standing (assoc #'st/of-design
                      (fn [p id d] (if (and (mine? p id) (contains? designs (:seq d)))
                                     (get designs (:seq d))
                                     (of-design p id d))))
      status (assoc #'ws/closure (fn [w] (if (whole? whole w) (:closure s) (closure w)))
                    #'ws/activation (fn [w] (if (whole? whole w) (:activation s) (activation w))))
      owed (assoc #'pl/owed-blocker
                  (fn [p id] (if (mine? p id) (:seq (first (vals owed))) (owed-blocker p id))))
      grants (assoc #'ws/unspent-grants
                    (fn [p id] (if (mine? p id) (or (:grants (first (vals grants))) []) (unspent p id)))))))

;; ── standing per (ws, design-seq) ────────────────────────────────────────────

(defn designs-in-span
  "The seqs of the designs in workstream record `w`'s current generation's span, oldest first."
  [w]
  (->> (ledger/current-span (:entries w)) (filter #(= :design (:kind %))) (map :seq) sort vec))

(defn standing-of
  "Today's standing of every design in the current span of workstream `ws-id`, as
   [{:design-seq n :standing s}]: `standing/of-design` of each design `ws/entry-at-seq` reads (a
   design that does not read is no row). Read through whatever core the caller is answered by."
  [project ws-id]
  (when-let [w (ws/read-ws project ws-id)]
    (vec (for [n (designs-in-span w)
               :let [d (ws/entry-at-seq project ws-id n)]
               :when d]
           {:design-seq n :standing (st/of-design project ws-id d)}))))

(defn standing-entry? [row] (contains? reading/footed-kinds (:kind row)))

(defn standing-mark
  "`:standing-marks`'s group function: the standing entry at [ws seq] as what it cites
   (`reading/mark`), with the digest of its content. An entry is parsed for its citations here,
   once."
  [_ {:keys [e]}]
  (for [row (vals e)]
    (assoc (reading/mark row (rv/parsed (:kind row) (:content-digest row)))
           :ws (:ws row) :content-digest (:content-digest row))))

(defn places? [mark] (reading/places? mark))
(defn baseline-mark? [mark] (= :baseline (:kind mark)))
(defn intent-mark? [mark] (= :intent (:kind mark)))
(defn premised? [mark] (and (= :design (:kind mark)) (some? (:premise mark))))

(defn chain-rows
  "`:baseline-chains`'s and `:goal-chains`'s group function: one row per :supersedes chain of the
   workstream's records of that kind (`reading/chains`)."
  [{k :ws} {:keys [marks]}]
  (map #(assoc % :ws k) (reading/chains (vals marks))))

(defn design-footing
  "`:design-footing`'s group function: one row per design in the workstream's current span, naming
   what its standing rests on (`reading/footings`). The one relation of standing's that reads the
   whole workstream; a row of it moves only when what places that design does."
  [{k :ws} {:keys [live marks]}]
  (when (seq live)
    (map #(assoc % :ws k) (reading/footings (vals marks)))))

(defn premises-row
  "`:design-premises`'s group function: the claims a design rests on (`model/premises`), from its
   content and its survey's — so nothing appended later derives them again."
  [gk {:keys [design survey]}]
  (let [entry (fn [rows] (some #(rv/parsed (:kind %) (:content-digest %)) (vals rows)))]
    [(assoc gk :derived (model/premises (entry survey) (entry design)))]))

(defn standing-row
  "`:standing`'s group function, one design's: `reading/of-design-on` its footing — the marks its
   footing row holds, those of the chains that row names and those about the design. No row when it
   does not read."
  [{k :ws d :design-seq :as gk} {:keys [footing about premise goal base-goal premises]}]
  (let [[project id] (split-key k)
        marks (concat (mapcat :rows (vals footing)) (vals about)
                      (mapcat :marks (mapcat vals [premise goal base-goal])))
        entry (fn [m] (some-> (rv/parsed (:kind m) (:content-digest m)) (assoc :seq (:seq m) :at (:at m))))]
    (when-let [st (reading/of-design-on project id d marks (:derived (first (vals premises))) entry)]
      [(assoc gk :standing st)])))

(defn never-cold
  "The tier of a relation whose groups all stay warm: it holds no row."
  [_ _]
  nil)

;; ── pipeline/of and pipeline/status ──────────────────────────────────────────

(defn ledger-of
  "The ledger of group workstream `g` as a pure reading is handed it, each entry the parse of the
   content its digest names."
  [g]
  (let [rows (into {} (map (juxt :seq identity)) (get-in g [:whole :entries]))]
    (ledger/read-by (:project g) (:id g) (get-in g [:whole :entries])
                    (fn [n]
                      (let [{:keys [kind at]} (rows n)]
                        (some-> (rv/parsed kind (get (:digests g) n)) (assoc :seq n :at at)))))))

(defn pipeline-row
  "`:pipeline`'s group function: the pure `reading.pipeline/status` over the workstream's ledger, its
   binding, the standing rows, its units' sessions (`:ws-sessions`) and — for a drain or a slice —
   its position across groups."
  [{k :ws} {:keys [live rec sessions ix standing binding slice-pos drain-pos]}]
  (when-let [g (workstream-of k live rec sessions ix)]
    [{:ws k
      :status (pipeline/status (ledger-of g)
                               {:binding         (binding-of binding)
                                :standings       (into {} (map (juxt :design-seq :standing)) (vals standing))
                                :recipe-position (first (concat (vals drain-pos) (vals slice-pos)))
                                :sessions        (mapv :name (answers/unit-sessions (:state g)))})}]))

;; ── the board row ────────────────────────────────────────────────────────────

(defn entry-of
  "Today's held board row of workstream `ws-id` (`work/compute-entry`) without its :reads — the
   trace of what it read, which is the hand-built incrementality a relation's own trace replaces.
   Read through whatever core the caller is answered by."
  [project ws-id]
  (some-> (#'work/compute-entry project ws-id) (dissoc :reads)))

(defn gate-parts
  "The two cards `board/row-gate` chooses between for board row `entry` of workstream `ws-id`, each
   where it is made: the core's ask (`board/core-gate`) and the card its needs make
   (`board/needs-gate`) — read only where the row owes a card, as `board/entry` reads its :gate.
   `row-gate` is the first of them that is there."
  [project entry]
  (let [row (:row entry)
        needs (get-in row [:status :needs])]
    (when (and needs (card/owes-card? row (:settled? entry)))
      (let [tag #(some-> % (assoc :needs needs))
            ws-id (:ws-id row)
            in (#'board/heard
                (#'work/inputs project ws-id (ws/read-ws project ws-id) (#'work/core-of project ws-id)))]
        {:ask (tag (board/core-gate in row))
         :needs (tag (board/needs-gate in row))}))))

(defn askers
  "Today's functions whose reads their requests alone do not tell apart, each recorded as its own
   (`group/asking-as`): whether a failed start is held, where a queued change stands, whether a
   drain's slice is open, and the
   newest record of one kind, whose request names a seq and never the kind."
  []
  {#'work/held-start? (group/asking-as :held-start @#'work/held-start?)
   #'work/in-queue (group/asking-as :in-queue @#'work/in-queue)
   #'work/open-slice? (group/asking-as :open-slice @#'work/open-slice?)
   #'records/newest-record (let [newest @#'records/newest-record]
                             (fn [k kind] ((group/asking-as [:newest-record kind] newest) k kind)))})

(defn board-row
  "`:board-row`'s group function: the workstream's held board row, over its `:pipeline` row (the
   status `with-status` reads for an unsettled row; a settled row short-circuits on its closure,
   `board/finished?`, and reads none), the R1 cells, the standing rows, its binding, its claim's
   loop progress and a drain's open slices. Whether its failed start is held and where its queued
   change stands are the reads no relation declares yet (`group/known-exception`)."
  [{k :ws} {:keys [live rec core ix pipeline progress open-slices] :as reads}]
  (when-let [g (workstream-of k live rec core ix)]
    (let [status (:status (first (vals pipeline)))
          pl-status @#'pl/status
          open-slice? @#'work/open-slice?
          p (:progress (first (vals progress)))]
      (group/run :board-row k (:state g) (:digests g)
                 (assoc (merge (askers) (cell-overrides g reads))
                        ;; a drain's slices, from their own closures and core states (`:open-slice`)
                        #'work/open-slice? (fn [p id] (if (= id (:id g)) (boolean (seq open-slices)) (open-slice? p id)))
                        #'pl/status (fn [p id] (if (and status (= id (:id g))) status (pl-status p id)))
                        ;; the claim's round's progress, from its loop's newest :progress record
                        ;; joined on the claim's loop (`:claim-progress`)
                        #'act/with-progress (fn [_ claim] (if p (assoc claim :progress p) claim)))
                 #(let [e (entry-of (:project g) (:id g))]
                    [{:ws k :entry e :gate-parts (gate-parts (:project g) e)}])))))

;; ── the declaration ──────────────────────────────────────────────────────────

(def ^:private ix-bound
  "The bound on a workstream's ledger slice: exceeding it fails the step, so it is generous; the
   bench reports the largest slice it met."
  8192)

(def ^:private standing-key
  "What a standing group is keyed by: its design, and the chains its footing names, so a chain's row
   reaches the designs on that chain alone. The output is keyed by the whole of it: a design whose
   chain is renamed leaves one group for another within a step, and two groups never share a key."
  [:ws :design-seq :premise-chain :goal-chain :base-goal-chain])

(def ^:private premises-key "A design, and the survey it is written over." [:ws :about :premise])

(def slice
  "The R2 relations, as R3 reshaped them."
  {:standing-entries {:select {:from :ledger-index :where `standing-entry?}}
   ;; what each standing entry cites; every relation below reads these, and parses nothing but what
   ;; `of-design` weighs whole
   :standing-marks {:group [:ws :seq] :key [:ws :seq] :fn `standing-mark
                    :reads {:e {:rel :standing-entries :bounded 1}}}
   :footing-marks {:select {:from :standing-marks :where `places?}}
   :baseline-marks {:select {:from :standing-marks :where `baseline-mark?}}
   :intent-marks {:select {:from :standing-marks :where `intent-mark?}}
   :baseline-chains {:group [:ws] :key [:ws :chain] :fn `chain-rows
                     :reads {:marks {:rel :baseline-marks :bounded ix-bound}}}
   :goal-chains {:group [:ws] :key [:ws :chain] :fn `chain-rows
                 :reads {:marks {:rel :intent-marks :bounded ix-bound}}}
   :design-footing {:group [:ws] :key standing-key :fn `design-footing
                    :reads {:live {:rel :ws-live :bounded 1}
                            :marks {:rel :footing-marks :bounded ix-bound}}}
   :premised-designs {:select {:from :standing-marks :where `premised?}}
   :premises-cold {:group premises-key :key premises-key :fn `never-cold
                   :reads {:design {:rel :premised-designs :bounded 1}}}
   :design-premises {:group premises-key :key premises-key :fn `premises-row :tier :premises-cold
                     :reads {:design {:rel :premised-designs :bounded 1}
                             :survey {:rel :baseline-marks :by [:ws :seq] :on [:ws :premise]
                                      :broadcast true :bounded 1}}}
   :standing-cold {:group standing-key :key standing-key :fn `never-cold
                   :reads {:footing {:rel :design-footing :bounded 1}}}
   :standing {:group standing-key :key standing-key :fn `standing-row :tier :standing-cold
              :reads {:footing {:rel :design-footing :bounded 1}
                      :about {:rel :standing-marks :by [:ws :about] :on [:ws :design-seq]
                              :broadcast true :bounded ix-bound}
                      :premises {:rel :design-premises :by [:ws :about] :on [:ws :design-seq]
                                 :broadcast true :bounded 1}
                      :premise {:rel :baseline-chains :by [:ws :chain] :on [:ws :premise-chain]
                                :broadcast true :bounded 1}
                      :goal {:rel :goal-chains :by [:ws :chain] :on [:ws :goal-chain]
                             :broadcast true :bounded 1}
                      :base-goal {:rel :goal-chains :by [:ws :chain] :on [:ws :base-goal-chain]
                                  :broadcast true :bounded 1}}}

   :pipeline {:group [:ws] :key [:ws] :fn `pipeline-row
              :reads {:live {:rel :ws-live :bounded 1}
                      :rec {:rel :ws-record :bounded 1}
                      :sessions {:rel :ws-sessions :bounded 1}
                      :ix {:rel :ledger-index :bounded ix-bound}
                      :standing {:rel :standing :bounded ix-bound}
                      :binding {:rel :binding}
                      :slice-pos {:rel :slice-position :bounded 1}
                      :drain-pos {:rel :drain-position :bounded 1}}}

   :board-row {:group [:ws] :key [:ws] :fn `board-row
               :reads {:live {:rel :ws-live :bounded 1}
                       :rec {:rel :ws-record :bounded 1}
                       :core {:rel :ws-core :bounded 1}
                       :ix {:rel :ledger-index :bounded ix-bound}
                       :pipeline {:rel :pipeline :bounded 1}
                       :standing {:rel :standing :bounded ix-bound}
                       :status {:rel :ws-status}
                       :owed {:rel :owed-blocker}
                       :grants {:rel :unspent-grants}
                       :binding {:rel :binding}
                       :slice-pos {:rel :slice-position :bounded 1}
                       :drain-pos {:rel :drain-position :bounded 1}
                       :progress {:rel :claim-progress :bounded 1}
                       :open-slices {:rel :open-slice :bounded 4096}}}})

(def relations
  "The R2 relations, in the order the report lists them."
  [:standing-entries :standing-marks :footing-marks :baseline-marks :intent-marks :baseline-chains
   :goal-chains :design-footing :design-premises :standing :pipeline :board-row])
