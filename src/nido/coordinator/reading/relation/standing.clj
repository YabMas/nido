(ns nido.coordinator.reading.relation.standing
  "How each design of a workstream stands, kept by relations: an entry reaches the designs its citations
   concern and no other.

   HIDES what of a ledger places a design, and so which of its designs an entry can move.

   Each public function is one relation's, by the name its docstring opens with; `nido.core.derived`
   declares them. The reading is `reading.standing`'s."
  (:require
   [nido.coordinator.reading.entry :as entry]
   [nido.coordinator.reading.relation.workstream :as workstream]
   [nido.coordinator.reading.standing :as standing]
   [nido.coordinator.report.model :as model]))

(defn ^{:malli/schema [:=> [:cat :map] :boolean]} standing-entry?
  "`:standing-entries`: whether an entry is of a kind a design's standing is read from."
  [row]
  (contains? standing/footed-kinds (:kind row)))

(defn ^{:malli/schema [:=> [:cat :map :map] [:sequential :map]]} mark
  "`:standing-marks`: a standing entry as what it cites (`standing/mark`), with the digest its content is
   kept under."
  [_ {:keys [e]}]
  (for [{:keys [ws kind content-digest] :as row} (vals e)]
    (assoc (standing/mark row (entry/parsed kind content-digest)) :ws ws :content-digest content-digest)))

(defn ^{:malli/schema [:=> [:cat :map] :boolean]} baseline?
  "`:baseline-marks`: whether a mark is a baseline's."
  [mark]
  (= :baseline (:kind mark)))

(defn ^{:malli/schema [:=> [:cat :map] :boolean]} intent?
  "`:intent-marks`: whether a mark is an intent's."
  [mark]
  (= :intent (:kind mark)))

(defn ^{:malli/schema [:=> [:cat :map] :boolean]} premised?
  "`:premised-designs`: whether a mark is a design's that names the survey it is written over."
  [mark]
  (and (= :design (:kind mark)) (some? (:premise mark))))

(defn ^{:malli/schema [:=> [:cat :map :map] [:sequential :map]]} chains
  "`:baseline-chains` and `:goal-chains`: each chain of records of one kind that replace one another
   (`standing/chains`)."
  [{k :ws} {:keys [marks]}]
  (map #(assoc % :ws k) (standing/chains (vals marks))))

(defn ^{:malli/schema [:=> [:cat :map :map] [:sequential :map]]} footings
  "`:design-footing`: of each design in the workstream's current generation, what its standing rests on
   (`standing/footings`). The one of these that reads the whole workstream: a row of it moves only when
   what places that design does."
  [{k :ws} {:keys [live marks]}]
  (when (seq live)
    (map #(assoc % :ws k) (standing/footings (vals marks)))))

(defn ^{:malli/schema [:=> [:cat :map :map] :nil]} never
  "`:premises-cold` and `:standing-cold`: the tier of a relation whose groups all stay warm."
  [_ _]
  nil)

(defn ^{:malli/schema [:=> [:cat :map :map] [:sequential :map]]} premises
  "`:design-premises`: the claims a design rests on (`model/premises`), of its content and its survey's,
   so nothing appended later derives them again."
  [gkey {:keys [design survey]}]
  (let [entry (fn [marks] (some #(entry/parsed (:kind %) (:content-digest %)) (vals marks)))]
    [(assoc gkey :derived (model/premises (entry survey) (entry design)))]))

(defn ^{:malli/schema [:=> [:cat :map :map] [:sequential :map]]} standing
  "`:standing`: how one design stands (`standing/of-design-on`), over what its footing row holds, the
   chains that row names and the marks about it. No row for a design that does not read."
  [{k :ws d :design-seq :as gkey} {:keys [footing about premise goal base-goal premises]}]
  (let [[project ws-id] (workstream/split-key k)
        marks (concat (mapcat :rows (vals footing)) (vals about)
                      (mapcat :marks (mapcat vals [premise goal base-goal])))]
    (when-let [s (standing/of-design-on project ws-id d marks (:derived (workstream/only premises)) workstream/entry-of)]
      [(assoc gkey :standing s)])))
