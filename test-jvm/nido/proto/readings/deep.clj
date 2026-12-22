(ns nido.proto.readings.deep
  "The R2 bench vocabulary, as R3 reshaped it: the deep per-workstream readings — standing per
   (ws, design-seq), `pipeline/of` and `pipeline/status`, and the board row — declared beside the
   R1 slice (`nido.proto.readings.vocab`) as group functions.

   Standing is the pure reading itself (`nido.coordinator.reading.standing`), handed the ledger its
   relations hold (L3 layer 3). Each of the others is today's function, run inside its group (`nido.proto.readings.group`): the one
   definition of the reading, handed only what the declaration names —
   - its workstream's identity and the part of its state the readings read (`:ws-state`'s :record
     and :core aspects), its ledger (`:ledger-index`), and each entry's content by digest;
   - the R1 cells and the standing rows, which answer the functions that would derive them again
     (`group/run`'s overrides): `standing/of-design` from `:standing`, `ws/closure` and
     `ws/activation` from `:ws-status`, the unanswered blocker from `:owed-blocker`,
     `ws/unspent-grants` from `:unspent-grants`, and the board row's `pipeline/status` from
     `:pipeline`;
   - the recipe the workstream runs, bound when it opened, again at each activation, or by the
     backfill (`:binding`, over the writer's `:recipe-bound` facts), which answers
     `ws/recipe-binding` — and so R2's registry broadcast (`:declared`) is gone;
   - the cross-workstream readings R3 declares (`nido.proto.readings.across`): a drain's or a
     slice's position (`:drain-position`, `:slice-position`) and the claim's loop progress
     (`:claim-progress`), which answer `drain/drain-position`, `drain/slice-position` and the
     activity reading's progress;
   - the discard rule (`:ws-live`): a stream that does not read as a workstream answers nothing,
     as `ws/read-ws` answers nil for it.
   Every other read is undeclared: recorded and answered as nothing. The oracle answers it from
   the whole store, so an undeclared read that matters is a disagreement.

   R3 reshaped three of R2's relations, each measured against R2's run: standing is grouped per
   (ws, design-seq), reading the entries that cite its design and the span-wide ones, so an
   approval, a verdict or a clearance repairs one design; the pipeline reads the units' sessions
   (`:ws-sessions`), not the core with its Jobs, so a Job's step repairs no placement; and the
   registry is read as each workstream's binding."
  (:require [nido.coordinator.lane.pipeline :as pl]
            [nido.coordinator.reading.ledger :as ledger]
            [nido.coordinator.reading.standing :as reading]
            [nido.coordinator.record.standing :as st]
            [nido.coordinator.record.workstream :as ws]
            [nido.coordinator.record.drain :as dr]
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
        unanswered @#'pl/unanswered-blocker
        unspent @#'ws/unspent-grants
        mine? (fn [p id] (and (= (name p) (name (:project g))) (= id (:id g))))]
    (cond-> {#'ws/recipe-binding (let [orig @#'ws/recipe-binding b (binding-of binding)]
                                   (fn [p id] (if (mine? p id) b (orig p id))))
             ;; a drain's and a slice's positions, from the relations R3 declares across groups
             #'dr/slice-position (let [orig @#'dr/slice-position]
                                   (fn [p w] (if (= (:id w) (:id g)) (:position (first (vals slice-pos))) (orig p w))))
             #'dr/drain-position (let [orig @#'dr/drain-position]
                                   (fn [p w] (if (= (:id w) (:id g)) (:position (first (vals drain-pos))) (orig p w))))}
      standing (assoc #'st/of-design
                      (fn [p id d] (if (and (mine? p id) (contains? designs (:seq d)))
                                     (get designs (:seq d))
                                     (of-design p id d))))
      status (assoc #'ws/closure (fn [w] (if (whole? whole w) (:closure s) (closure w)))
                    #'ws/activation (fn [w] (if (whole? whole w) (:activation s) (activation w))))
      owed (assoc #'pl/unanswered-blocker
                  (fn [p id w] (if (mine? p id) (:seq (first (vals owed))) (unanswered p id w))))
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

(def standing-kinds
  "The entry kinds `reading/of-design` reads — those it weighs the content of, the designs, and the
   :merged and :generation rows it reads off the index alone (`survey-predates-merge`, the span's
   cut). A retraction of any other kind is cut as it is over the whole ledger: neither counts as
   spanless."
  (into (reading/weighs :of-design) #{:design :merged :generation}))

(defn standing-entry? [row] (contains? standing-kinds (:kind row)))

(def cite-kinds
  "The kinds of standing entry that are about one design, and how each names it: an approval and a
   clearance under [:design :seq], a verdict under :design-seq (`standing/of-design` filters each by
   the design it asks of, so one naming another design changes nothing it answers)."
  {:design-approved #(get-in % [:design :seq])
   :design-cleared #(get-in % [:design :seq])
   :design-verdict :design-seq})

(defn cited-design
  "The design index row `row` is about: a design is about itself (`standing/of-design` reads the
   design it is asked of, never another), and an entry of `cite-kinds` that parses is about the
   design it names; nil otherwise — an entry of every other kind, and one that does not parse,
   which `standing/readable` counts against every design."
  [row]
  (if (= :design (:kind row))
    (:seq row)
    (when-let [f (cite-kinds (:kind row))]
      (some-> (rv/parsed (:kind row) (:content-digest row)) f))))

(defn span-wide?
  "Whether standing entry `row` bears on every design of its workstream: it is about no one design
   (`cited-design`)."
  [row]
  (nil? (cited-design row)))

(defn design-cite
  "`:design-cites`'s group function: the standing entry at [ws seq], with the design it is about
   (:design-seq), when it is about one."
  [_ {:keys [e]}]
  (for [row (vals e)
        :let [d (cited-design row)]
        :when d]
    (assoc row :design-seq d)))

(defn design-span
  "`:design-span`'s group function: one row per design in the workstream's current span, over its
   standing entries (the designs, and the generation openings and retractions the span is cut by)."
  [{k :ws} {:keys [live rec ix]}]
  (when-let [g (workstream-of k live rec nil ix)]
    (for [n (designs-in-span (:whole g))] {:ws k :design-seq n})))

(defn- handed
  "The ledger the index `rows` of workstream `k` make, with the entries reading `r` weighs parsed by
   the digest each row names — what `reading.standing` is handed, built from relations alone."
  [k rows r]
  (let [[project id] (split-key k)
        rows (sort-by :seq rows)
        parsed (fn [kind]
                 (into [] (keep (fn [row]
                                  (when (= kind (:kind row))
                                    (some-> (rv/parsed kind (:content-digest row))
                                            (assoc :seq (:seq row) :at (:at row))))))
                       rows))]
    (ledger/handed project id (mapv #(dissoc % :ws :content-digest :design-seq) rows)
                   (into {} (map (juxt identity parsed)) (conj (reading/weighs r) :design)))))

(defn standing-row
  "`:standing`'s group function, one design's: the pure `reading.standing/of-design` of design `d`
   of the group's workstream, over the span-wide standing entries and the entries about `d` alone —
   an approval, a verdict or a clearance about another design is not handed to it, and repairs
   nothing here. No row when `d` is not in the current span or does not read, or the discard rule
   reads the stream as no workstream."
  [{k :ws d :design-seq} {:keys [span live rec wide cited]}]
  (when (and (seq span) (seq live) (seq rec))
    (let [l (handed k (concat (vals wide) (vals cited)) :of-design)]
      (when-let [dd (ledger/entry-at l :design d)]
        [{:ws k :design-seq d :standing (reading/of-design l dd)}]))))

(defn never-cold
  "The tier of a relation whose groups all stay warm: it holds no row."
  [_ _]
  nil)

;; ── pipeline/of and pipeline/status ──────────────────────────────────────────

(defn pipeline-row
  "`:pipeline`'s group function: the workstream's `pipeline/status`, whose :position is
   `pipeline/of`, over its units' sessions (`:ws-sessions`), the R1 cells, the standing rows, its
   binding and — for a drain or a slice — its position across groups."
  [{k :ws} {:keys [live rec sessions ix] :as reads}]
  (when-let [g (workstream-of k live rec sessions ix)]
    (group/run :pipeline k (:state g) (:digests g) (cell-overrides g reads)
               #(vector {:ws k :status (pl/status (:project g) (:id g))}))))

;; ── the board row ────────────────────────────────────────────────────────────

(defn entry-of
  "Today's held board row of workstream `ws-id` (`work/compute-entry`) without its :reads — the
   trace of what it read, which is the hand-built incrementality a relation's own trace replaces.
   Read through whatever core the caller is answered by."
  [project ws-id]
  (some-> (#'work/compute-entry project ws-id) (dissoc :reads)))

(defn gate-parts
  "The two cards `work/row-gate` chooses between for board row `entry` of workstream `ws-id`, each
   where it is made: the core's ask (`work/core-gate`) and the card its needs make (a landing, a
   failed start or else a stall, a move its position owes) — read only where the row owes a card,
   as `compute-entry` reads its :gate. `row-gate` is the first of them that is there.
   A SECOND DEFINITION of `row-gate`'s dispatch (as across's `slice-unlandable` is of
   `ws/slice-unlandable`): `:gate-ops`'s agreement with `gates*` shows that this split, put back
   together as a keyed union with an anti-join, gives today's cards on these copies — not that it
   splits `row-gate` as `row-gate` would, where the two never both occur."
  [project entry]
  (let [row (:row entry)
        needs (get-in row [:status :needs])]
    (when (and needs (#'work/owes-card? row (:settled? entry)))
      (let [tag #(some-> % (assoc :needs needs))]
        {:ask (tag (#'work/core-gate project row))
         :needs (tag (case needs
                       :landing (#'work/landing-gate project row)
                       :system-error (or (#'work/failure-gate project row) (#'work/stall-gate project row))
                       :ask (#'work/ledger-gate project row)
                       nil))}))))

(defn board-row
  "`:board-row`'s group function: the workstream's held board row, over its `:pipeline` row (the
   status `with-status` reads for an unsettled row; a settled row short-circuits on its closure,
   `work/finished?`, and reads none), the R1 cells, the standing rows, its binding and its claim's
   loop progress."
  [{k :ws} {:keys [live rec core ix pipeline progress] :as reads}]
  (when-let [g (workstream-of k live rec core ix)]
    (let [status (:status (first (vals pipeline)))
          pl-status @#'pl/status
          p (:progress (first (vals progress)))]
      (group/run :board-row k (:state g) (:digests g)
                 (assoc (cell-overrides g reads)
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

(def slice
  "The R2 relations, as R3 reshaped them."
  {:standing-entries {:select {:from :ledger-index :where `standing-entry?}}
   ;; the standing entries about one design, keyed by it, and those about every design
   :design-cites {:group [:ws :seq] :key [:ws :seq] :fn `design-cite
                  :reads {:e {:rel :standing-entries :bounded 1}}}
   :standing-wide {:select {:from :standing-entries :where `span-wide?}}
   :design-span {:group [:ws] :key [:ws :design-seq] :fn `design-span
                 :reads {:live {:rel :ws-live :bounded 1}
                         :rec {:rel :ws-record :bounded 1}
                         :ix {:rel :standing-entries :bounded ix-bound}}}
   :standing-cold {:group [:ws :design-seq] :key [:ws :design-seq] :fn `never-cold
                   :reads {:span {:rel :design-span :bounded 1}}}
   :standing {:group [:ws :design-seq] :key [:ws :design-seq] :fn `standing-row :tier :standing-cold
              :reads {:span {:rel :design-span :bounded 1}
                      :cited {:rel :design-cites :by [:ws :design-seq] :bounded ix-bound}
                      :wide {:rel :standing-wide :by [:ws] :on [:ws] :broadcast true :bounded ix-bound}
                      :live {:rel :ws-live :by [:ws] :on [:ws] :broadcast true :bounded 1}
                      :rec {:rel :ws-record :by [:ws] :on [:ws] :broadcast true :bounded 1}}}

   :pipeline {:group [:ws] :key [:ws] :fn `pipeline-row
              :reads {:live {:rel :ws-live :bounded 1}
                      :rec {:rel :ws-record :bounded 1}
                      :sessions {:rel :ws-sessions :bounded 1}
                      :ix {:rel :ledger-index :bounded ix-bound}
                      :standing {:rel :standing :bounded ix-bound}
                      :status {:rel :ws-status}
                      :owed {:rel :owed-blocker}
                      :grants {:rel :unspent-grants}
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
                       :progress {:rel :claim-progress :bounded 1}}}})

(def relations
  "The R2 relations, in the order the report lists them."
  [:standing-entries :design-cites :standing-wide :design-span :standing :pipeline :board-row])
