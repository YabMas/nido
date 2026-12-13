(ns nido.proto.readings.deep
  "The R2 bench vocabulary: the deep per-workstream readings — standing per (ws, design-seq),
   `pipeline/of` and `pipeline/status`, and the board row — declared beside the R1 slice
   (`nido.proto.readings.vocab`) as group functions.

   Each is today's function, run inside its group (`nido.proto.readings.group`): the one
   definition of the reading, handed only what the declaration names —
   - its workstream's identity and the part of its state the readings read (`:ws-state`'s :record
     and :core aspects), its ledger (`:ledger-index`), and each entry's content by digest;
   - the R1 cells and the standing rows, which answer the functions that would derive them again
     (`group/run`'s overrides): `standing/of-design` from `:standing`, `ws/closure` and
     `ws/activation` from `:ws-status`, the unanswered blocker from `:owed-blocker`,
     `ws/unspent-grants` from `:unspent-grants`, and the board row's `pipeline/status` from
     `:pipeline`;
   - the project registry's :qa and :landing (`ws/declared`), as `:declared`, a base relation the
     bench posts at load, read as a broadcast;
   - the discard rule (`:ws-live`): a stream that does not read as a workstream answers nothing,
     as `ws/read-ws` answers nil for it. Its broadcast is withheld under the tier `:ws-gone`.
   Every other read is undeclared: recorded and answered as nothing, as the oracle answers it."
  (:require [nido.coordinator.lane.pipeline :as pl]
            [nido.coordinator.record.generation :as generation]
            [nido.coordinator.record.standing :as st]
            [nido.coordinator.record.workstream :as ws]
            [nido.coordinator.work :as work]
            [nido.platform.project :as project]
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

(defn- declared-of
  "`ws/declared` answered from the `:declared` rows: what `project/qa` and `project/landing` read
   of a project's registry entry, with the entry the rows hold for it — none for a project the
   registry does not name, which each reads as its default."
  [decl]
  (let [entries (into {} (map (fn [r] [(:project r) (into {} (remove (comp nil? val)) (dissoc r :project))])) (vals decl))]
    (fn [what project]
      (with-redefs-fn {#'project/get-project (fn [n] (get entries n))}
        #(case what
           :qa (project/qa project)
           :landing (project/landing project))))))

(defn- cell-overrides
  "The functions today's readings call that a declared cell answers, for group workstream `g`:
   {var f}, each answering from the cell for `g`'s workstream and as before for any other."
  [g {:keys [standing status owed grants decl]}]
  (let [designs (into {} (map (fn [r] [(:design-seq r) (:standing r)])) (vals standing))
        s (first (vals status))
        whole {:id (:id g) :entries (get-in g [:whole :entries])}
        of-design @#'st/of-design
        closure @#'ws/closure
        activation @#'ws/activation
        unanswered @#'pl/unanswered-blocker
        unspent @#'ws/unspent-grants
        mine? (fn [p id] (and (= (name p) (name (:project g))) (= id (:id g))))]
    (cond-> {#'ws/declared (declared-of decl)}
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
  (->> (generation/current-span (:entries w)) (filter #(= :design (:kind %))) (map :seq) sort vec))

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
  "The entry kinds `standing/of-design` reads — the six `readable` counts, the designs and the
   baselines they cite, :merged (`survey-predates-merge`) and the :generation openings the current
   span is cut at. A retraction of any other kind is cut as it is over the whole ledger: neither
   counts as spanless."
  #{:design :retraction :design-approved :baseline :design-verdict :intent :design-cleared
    :merged :generation})

(defn standing-entry? [row] (contains? standing-kinds (:kind row)))

(defn standing-rows
  "`:standing`'s group function: one row per design in the current span, keyed [:ws :design-seq],
   over the entries of `standing-kinds` alone (`:standing-entries`) — an entry of any other kind
   repairs no standing — and the workstream's identity: no state of the core."
  [{k :ws} {:keys [live rec ix]}]
  (when-let [g (workstream-of k live rec nil ix)]
    (group/run :standing k (:state g) (:digests g) {}
               #(mapv (fn [r] (assoc r :ws k)) (standing-of (:project g) (:id g))))))

;; ── pipeline/of and pipeline/status ──────────────────────────────────────────

(defn pipeline-row
  "`:pipeline`'s group function: the workstream's `pipeline/status`, whose :position is
   `pipeline/of`, over the R1 cells and the standing rows."
  [{k :ws} {:keys [live rec core ix] :as reads}]
  (when-let [g (workstream-of k live rec core ix)]
    (group/run :pipeline k (:state g) (:digests g) (cell-overrides g reads)
               #(vector {:ws k :status (pl/status (:project g) (:id g))}))))

;; ── the board row ────────────────────────────────────────────────────────────

(defn entry-of
  "Today's held board row of workstream `ws-id` (`work/compute-entry`) without its :reads — the
   trace of what it read, which is the hand-built incrementality a relation's own trace replaces.
   Read through whatever core the caller is answered by."
  [project ws-id]
  (some-> (#'work/compute-entry project ws-id) (dissoc :reads)))

(defn board-row
  "`:board-row`'s group function: the workstream's held board row, over its `:pipeline` row (the
   status `with-status` reads for an unsettled row; a settled row short-circuits on its closure,
   `work/finished?`, and reads none), the R1 cells and the standing rows."
  [{k :ws} {:keys [live rec core ix pipeline] :as reads}]
  (when-let [g (workstream-of k live rec core ix)]
    (let [status (:status (first (vals pipeline)))
          pl-status @#'pl/status]
      (group/run :board-row k (:state g) (:digests g)
                 (assoc (cell-overrides g reads)
                        #'pl/status (fn [p id] (if (and status (= id (:id g))) status (pl-status p id))))
                 #(vector {:ws k :entry (entry-of (:project g) (:id g))})))))

;; ── the declaration ──────────────────────────────────────────────────────────

(def ^:private ix-bound
  "The bound on a workstream's ledger slice: exceeding it fails the step, so it is generous; the
   bench reports the largest slice it met."
  8192)

(def slice
  "The R2 relations."
  {;; the registry's declarations, posted by the bench at load: {project qa landing}
   ;; (a base relation; see `base`)

   :standing-entries {:select {:from :ledger-index :where `standing-entry?}}
   :standing {:group [:ws] :key [:ws :design-seq] :fn `standing-rows
              :reads {:live {:rel :ws-live :bounded 1}
                      :rec {:rel :ws-record :bounded 1}
                      :ix {:rel :standing-entries :bounded ix-bound}}}

   :pipeline {:group [:ws] :key [:ws] :fn `pipeline-row :tier :ws-gone
              :reads {:live {:rel :ws-live :bounded 1}
                      :rec {:rel :ws-record :bounded 1}
                      :core {:rel :ws-core :bounded 1}
                      :ix {:rel :ledger-index :bounded ix-bound}
                      :standing {:rel :standing :bounded ix-bound}
                      :status {:rel :ws-status}
                      :owed {:rel :owed-blocker}
                      :grants {:rel :unspent-grants}
                      :decl {:rel :declared :by [] :on [] :broadcast true :bounded 256}}}

   :board-row {:group [:ws] :key [:ws] :fn `board-row :tier :ws-gone
               :reads {:live {:rel :ws-live :bounded 1}
                       :rec {:rel :ws-record :bounded 1}
                       :core {:rel :ws-core :bounded 1}
                       :ix {:rel :ledger-index :bounded ix-bound}
                       :pipeline {:rel :pipeline :bounded 1}
                       :standing {:rel :standing :bounded ix-bound}
                       :status {:rel :ws-status}
                       :owed {:rel :owed-blocker}
                       :grants {:rel :unspent-grants}
                       :decl {:rel :declared :by [] :on [] :broadcast true :bounded 256}}}})

(def base
  "The base relation the bench posts: the registry's declarations."
  {:declared {:key [:project] :attrs {:project :string :qa :any :landing :any}
              :append-only true}})

(def declaration
  "The R1 declaration with the R2 relations and the registry beside it."
  (-> rv/declaration
      (update :base merge base)
      (update :derived merge slice)))

(def relations
  "The R2 relations, in the order the report lists them."
  [:standing-entries :standing :pipeline :board-row])
