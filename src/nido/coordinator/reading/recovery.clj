(ns nido.coordinator.reading.recovery
  "What the clutch's recoveries say of the session starts that failed: which failures are settled,
   which are owed a recovery still, and which are held until the clutch runs other code. Pure over the
   records handed in — the recovery runs, what people decided about them, what a split kept, the start
   failures kept, the release that runs; whoever asks fetches them.

   A failure is HELD while a recovery's :session-phoned-home names it under a release built from the
   source the clutch runs now. Nothing else holds one: a diagnosis is not a hand-off."
  (:require [clojure.string :as str]))

(def adapter
  "The `:adapter` a recovery fire's payload carries, which is what makes a run a recovery."
  :session-recovery)

;; ── what one recovery run says ───────────────────────────────────────────────

(defn- cause-of-ref [ref-id]
  (first (str/split (str ref-id) #"@" 2)))

(defn- split-ids [s]
  (->> (str/split (str s) #",") (map str/trim) (remove str/blank?)))

(defn- outcomes-of [records]
  (mapcat :outcomes (filter #(= :session-restored (:kind %)) records)))

(defn- settled-by [records]
  (set (keep #(when (#{:restored :withdrawn} (:outcome %)) (:failure %)) (outcomes-of records))))

(defn- run-state
  "A recovery run's state as pacing and the page decide on it. A run that ended having settled
   everything it named is :done; one that ended leaving any of it owed is :awaiting-review when it
   recorded a blocker — it stopped for a person — and :failed otherwise, as one that died is."
  [{:keys [status records]} settled-all?]
  (case status
    :starting :queued
    :running  :running
    :done     (cond settled-all?                              :done
                    (some #(= :blocker (:kind %)) records)    :awaiting-review
                    :else                                     :failed)
    :failed))

(defn- first-named
  "The earliest failure a recovery's fire id `cause@failure[#n]` names, or nil."
  [ref-id]
  (some-> (second (str/split (str ref-id) #"@" 2)) (str/split #"#" 2) first))

(defn- closed?
  "Whether `records` end closed: their latest close or reopen is a close."
  [records]
  (= :closed (:kind (last (filter #(#{:closed :reopened} (:kind %)) records)))))

(defn ^{:malli/schema [:=> [:cat :any] :boolean]} recovery?
  "Whether the payload a run was fired with is a recovery's."
  [payload]
  (= adapter (keyword (:adapter payload))))

(defn ^{:malli/schema [:=> [:cat [:maybe :map] [:sequential :map]] :map]} said
  "What one recovery says of the failures, of the payload it was fired with and its records, oldest first:
   those :named on it, those its records settled (:settled), and whether those records end :closed?."
  [payload records]
  {:named   (-> (set (split-ids (:failures payload)))
                (into (some-> (first-named (:id payload)) vector))
                (into (map :failure) (outcomes-of records)))
   :settled (settled-by records)
   :closed? (closed? records)})

(defn- recovery-of
  "Recovery run `r` as `recoveries` answers it, `dropped` being the record of its dismissal, or nil,
   and `settled` every failure some recovery run settled."
  [{:keys [id records] :as r} dropped settled cause-of]
  (let [payload (-> r :run :payload)
        {:keys [named closed?] by-records :settled} (said payload records)
        closed  (or (some? dropped) closed?)
        mine    (if closed named by-records)
        state   (run-state r (every? (into settled mine) named))
        fired   (-> r :run :fired-at)
        last-at (or (some :at (reverse records)) fired)]
    {:ws-id    id
     :project  (:project r)
     :cause    (when cause-of
                 (cause-of (str (or (:cause payload) (cause-of-ref (:id payload))))))
     :closed   (when-not (#{:queued :running} state)
                 ;; Dismissed, it closed when the person said so, not when its run stopped.
                 {:at (or (:at dropped) last-at)
                  :outcome (or (when dropped :dismissed)
                               (when closed (some #(when (= :closed (:kind %)) (:outcome %)) (reverse records)))
                               (if (= :done state) :done :dropped))})
     :dismissed dropped
     :named    named
     :settled  mine
     :runs     [{:id id :state state :event-payload payload :error (:detail r)
                 :state-history [{:at fired :state :queued} {:at last-at :state state}]}]
     :entries  (group-by :kind records)}))

(defn ^{:malli/schema [:=> [:cat :map] [:vector :map]]}
  recoveries
  "Every recovery among `:runs` — the clutch's runs, each with its :project and its records — oldest
   first: its cause, whether and when it ended, the failures named on it, those it settled (every one
   it named, once it closed or a person dismissed it), the record of that dismissal, its runs, and its
   records under :entries by kind. `:dismissed` holds the dismissals by run id. What a split kept
   (`:kept`, its :recovery-kept records) is answered as one closed recovery with no runs, settling what
   it kept settled and holding what it kept held. `:cause-of` answers the cause a fire's key names now;
   without it every :cause is nil."
  [{:keys [runs dismissed kept cause-of]}]
  (let [rs      (->> runs
                     (filter #(recovery? (-> % :run :payload)))
                     (sort-by #(str (-> % :run :fired-at))))
        settled (into #{} (mapcat (comp settled-by :records)) rs)
        kept-settled (into #{} (mapcat :settled) kept)
        kept-held    (into [] (comp (mapcat :held) (distinct)) kept)]
    (cond-> (mapv #(recovery-of % (get dismissed (:id %)) settled cause-of) rs)
      (or (seq kept-settled) (seq kept-held))
      (conj {:ws-id "kept-settled" :cause "" :closed {:at nil :outcome :kept-settled}
             :named kept-settled :settled kept-settled :runs []
             :entries (if (seq kept-held) {:session-phoned-home kept-held} {})}))))

;; ── what is owed ─────────────────────────────────────────────────────────────

(defn ^{:malli/schema [:=> [:cat [:vector :map]] [:set :string]]}
  discharged-ids
  "The ids of every failure settled, and never owed again: recorded :restored or :withdrawn by one of
   `recoveries`, or named by one that closed."
  [recoveries]
  (into #{} (mapcat :settled) recoveries))

(defn ^{:malli/schema [:=> [:cat :map] :boolean]}
  own-start?
  "Whether kept failure `f` is the start of a recovery Run from before runs: a recovery whose own
   session cannot start is nothing another recovery could fix."
  [f]
  (= :session-failure (-> f :origin :source-type)))

(defn ^{:malli/schema [:=> [:cat [:sequential :map] [:vector :map]] [:vector :map]]}
  owed
  "Which of the kept `failures` are still owed a recovery: not settled (`discharged-ids`), and no
   recovery's own start (`own-start?`)."
  [failures recoveries]
  (let [discharged (discharged-ids recoveries)]
    (vec (remove #(or (discharged (:id %)) (own-start? %)) failures))))

;; ── what is held ─────────────────────────────────────────────────────────────

(defn ^{:malli/schema [:=> [:cat [:maybe :string]] [:maybe :string]]}
  release-source
  "The source a release named `release` was built from: the commit its name ends in
   (`<yyyyMMdd>-<HHmmss>-<commit>`, nido:core's release-name), or the whole name when it carries
   none. A hold is kept under this, not the release's name, so reinstalling the same code — an
   upgrade that changed nothing, or a split's new clutch installing what the source ran — keeps a
   failure held, and only a release built from other code lifts it."
  [release]
  (when release
    (or (second (re-find #"^\d{8}-\d{6}-(.+)$" release)) release)))

(defn ^{:malli/schema [:=> [:cat [:sequential :map]] [:set [:tuple :string [:maybe :string]]]]}
  phoned
  "The failures the :session-phoned-home `records` name, as [failure source] pairs: one for each
   failure a record names, under its :release's source (`release-source`) — every source any record
   names a failure under, not one per failure."
  [records]
  (into #{} (for [p records f (:failures p)] [f (release-source (:release p))])))

(defn ^{:malli/schema [:=> [:cat [:sequential :map] [:sequential :string] [:maybe :string]] [:set :string]]}
  held
  "Which of failures `ids` are held under `release`, the release the clutch runs now: those a
   :session-phoned-home of any of `recoveries` names under a release built from the same source,
   whatever other records name them under others; none when no release runs. A held failure is not
   restored, whatever else its cause owes, until the clutch runs another release."
  [recoveries ids release]
  (if release
    (let [named  (phoned (mapcat #(get-in % [:entries :session-phoned-home]) recoveries))
          source (release-source release)]
      (into #{} (filter #(contains? named [% source])) ids))
    #{}))

(defn ^{:malli/schema [:=> [:cat :map :string :string] :boolean]}
  held-start?
  "Whether session `session` of `project` has a failed start owed a recovery and held: among the
   start failures the clutch kept (`:failures`), not settled by its `:recoveries`, and held under the
   `:release` it runs. Its session stays failed until other code runs, unless a person retries it."
  [{:keys [failures recoveries release]} project session]
  (let [ids (->> (owed failures recoveries)
                 (filter #(and (= project (:project %)) (= session (:session %))))
                 (map :id))]
    (boolean (seq (held recoveries ids release)))))
