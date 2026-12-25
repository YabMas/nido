(ns nido.coordinator.reading.relation.workstream
  "One workstream as the relations over the core's log hold it, and what they say of it alone: the
   index rows of its ledger, how that ledger closed it, what it was bound to, and the progress of the
   review its claim names.

   HIDES how a workstream's ledger is put together from its rows, so a reading over relations is the
   reading the work plane asks, handed the same ledger.

   Each public function is one relation's, by the name its docstring opens with; `nido.core.derived`
   declares them. Pure over the rows they are handed and what is bound to read an entry."
  (:require
   [clojure.string :as str]
   [nido.coordinator.reading.entry :as entry]
   [nido.coordinator.reading.ledger :as ledger]
   [nido.coordinator.reading.standing :as standing]))

;; ── what the other relations put together from rows ──────────────────────────

(defn ^{:malli/schema [:=> [:cat [:maybe :map]] :any]} only
  "The one row of a read that holds at most one, or nil."
  [rows]
  (first (vals rows)))

(defn ^{:malli/schema [:=> [:cat :string] [:tuple :keyword :string]]} split-key
  "Stream key `<project>/<ws-id>` as [project ws-id]."
  [k]
  (let [i (str/index-of k "/")] [(keyword (subs k 0 i)) (subs k (inc i))]))

(defn ^{:malli/schema [:=> [:cat :string :string] :string]} sibling
  "The stream key of workstream `ws-id` of the project of stream `k`."
  [k ws-id]
  (str (name (first (split-key k))) "/" ws-id))

(defn ^{:malli/schema [:=> [:cat :map] [:maybe :map]]} entry-of
  "The entry index row `row` names, parsed and stamped with its :seq and :at, or nil when it does not
   read."
  [{:keys [kind content-digest seq at]}]
  (some-> (entry/parsed kind content-digest) (assoc :seq seq :at at)))

(defn ^{:malli/schema [:=> [:cat [:maybe :map]] [:sequential :map]]} entries-of
  "The entries the index rows of a read name, those that read, oldest first."
  [rows]
  (keep entry-of (sort-by :seq (vals rows))))

(defn ^{:malli/schema [:=> [:cat :string [:maybe :map]] :Ledger]} ledger-of
  "The ledger of stream `k` over the index rows a read holds of it, as a pure reading is handed it."
  [k rows]
  (let [[project ws-id] (split-key k)
        rows   (sort-by :seq (vals rows))
        by-seq (into {} (map (juxt :seq identity)) rows)]
    (-> (ledger/read-by project ws-id (mapv #(dissoc % :ws :content-digest) rows) #(some-> (by-seq %) entry-of))
        (ledger/with-text #(entry/text (:content-digest (by-seq %)))))))

(defn ^{:malli/schema [:=> [:cat :any] :map]} answered
  "What `f` answers, as {:ok it}; {:unreadable why} where it throws that the ledger claims an entry
   that cannot be read, which is what such a ledger says and no failure of the relation. Anything else
   it throws is thrown."
  [f]
  (try {:ok (f)}
       (catch clojure.lang.ExceptionInfo e
         (if (= :unreadable-ledger (:reason (ex-data e)))
           {:unreadable {:reason :unreadable-ledger :message (ex-message e)}}
           (throw e)))))

;; ── the ledger's index ───────────────────────────────────────────────────────

(defn ^{:malli/schema [:=> [:cat :map :map] :map]} index-add
  "`:ledger-index`'s add: each entry's index row by its seq, as the ledger holds it — :seq, :kind, :at
   and :ext stamped — with its stream and the digest its content is kept under."
  [acc {:keys [ws content row] :as r}]
  (assoc acc (:seq r)
         (-> (merge row (into {} (remove (comp nil? val)) (select-keys r [:seq :kind :at :ext])))
             (assoc :ws ws :content-digest content))))

(defn ^{:malli/schema [:=> [:cat :map] [:sequential :any]]} index-touches
  "`:ledger-index`'s touches: the one row an entry makes."
  [r]
  [[(:ws r) (:seq r)]])

(defn ^{:malli/schema [:=> [:cat :map :any] [:maybe :map]]} index-extract
  "`:ledger-index`'s extract."
  [acc [_ n]]
  (get acc n))

;; ── how it was closed ────────────────────────────────────────────────────────

(def ^:private closure-kinds (set standing/closure-kinds))

(defn ^{:malli/schema [:=> [:cat :map] :boolean]} closure-entry?
  "`:closure-entries`: whether an entry says whether the workstream stands settled."
  [row]
  (contains? closure-kinds (:kind row)))

(defn ^{:malli/schema [:=> [:cat :map :map] [:sequential :map]]} closure
  "`:ws-closure`: how the workstream's ledger says it stands settled (`standing/closure`), one row while
   it does."
  [{k :ws} {:keys [live entries]}]
  (when (seq live)
    (when-let [c (standing/closure (ledger-of k entries))]
      [{:ws k :closure c}])))

;; ── what it was bound to ─────────────────────────────────────────────────────

(defn ^{:malli/schema [:=> [:cat :map] :any]} fact-order
  "The order the facts of one stream were recorded in."
  [r]
  [(:tx r) (:i r)])

(defn ^{:malli/schema [:=> [:cat [:maybe :map] :map] :map]} binding-add
  "`:binding`'s add: the newest binding, handed in the order they were recorded."
  [_ r]
  r)

(defn ^{:malli/schema [:=> [:cat [:maybe :map] :any] [:maybe :map]]} binding-extract
  "`:binding`'s extract: whether the workstream's project declared :qa when it was last bound, and how
   it lands."
  [acc [ws]]
  (when acc {:ws ws :qa (:qa acc) :landing (:landing acc)}))

;; ── the progress of the review it is claimed for ─────────────────────────────

(defn ^{:malli/schema [:=> [:cat [:maybe :map] :map] [:maybe :map]]} progress-add
  "`:loop-progress`'s add: where the stream's newest :progress record is kept."
  [acc r]
  (if (and (= :progress (:kind r)) (or (nil? acc) (> (:seq r) (:seq acc))))
    {:seq (:seq r) :body (:body r)}
    acc))

(defn ^{:malli/schema [:=> [:cat [:maybe :map] :any] [:maybe :map]]} progress-extract
  "`:loop-progress`'s extract: the progress that record says."
  [acc [k]]
  (when-let [p (some-> acc :body entry/progress)]
    {:ws k :progress p}))

(defn ^{:malli/schema [:=> [:cat :map :map] [:sequential :map]]} claim-loop
  "`:claim-loop`: the stream of the loop that holds the workstream's review claim."
  [{k :ws} {:keys [core]}]
  (when-let [id (get-in (only core) [:core :state :review-claim :loop])]
    [{:ws k :loop (str "loop:" (sibling k id))}]))
