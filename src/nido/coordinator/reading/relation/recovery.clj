(ns nido.coordinator.reading.relation.recovery
  "Which sessions' failed starts are held on a nido defect, kept by relations: a failure kept, settled or
   phoned home, or the clutch running another release, reaches the starts it is about and no other.

   HIDES where a recovery's records are — a run's own, an archived one's journal, its project's recovery
   journal — and that what a split kept stands beside them.

   The rules are `reading.recovery`'s: what one recovery says of the failures (`said`), what it phoned
   home (`phoned`), and the source of a release (`release-source`). Each public function is one relation's,
   by the name its docstring opens with; `nido.core.derived` declares them. Pure over the rows they are
   handed and what is bound to read a record."
  (:require
   [clojure.string :as str]
   [nido.coordinator.reading.entry :as entry]
   [nido.coordinator.reading.recovery :as recovery]
   [nido.coordinator.reading.relation.workstream :as workstream]))

(defn- place
  "What holds the records of stream `k`: {:project :run} of a run or an archived one, {:project
   :journal? true} of a project's recovery journal, or nil."
  [k]
  (when-let [[_ kind project nm] (re-matches #"(work|journal):([^/]+)/(.+)" (str k))]
    (cond
      (= "work" kind)                  {:project project :run nm}
      (str/starts-with? nm "archive/") {:project project :run (subs nm (count "archive/"))}
      (= "recovery" nm)                {:project project :journal? true})))

;; ── the release that runs ────────────────────────────────────────────────────

(defn ^{:malli/schema [:=> [:cat [:maybe :map] :map] :map]} release-add
  "`:running-source`'s add: the release last recorded, handed in the order they were."
  [_ r]
  r)

(defn ^{:malli/schema [:=> [:cat [:maybe :map] :any] [:maybe :map]]} release-extract
  "`:running-source`'s extract: the source the release the clutch runs was built from."
  [acc [ws]]
  (when-let [source (recovery/release-source (:release acc))] {:ws ws :source source}))

;; ── what the recoveries say ──────────────────────────────────────────────────

(defn ^{:malli/schema [:=> [:cat :map] :boolean]} run-opening?
  "`:run-opened`: whether a stream's opening is a run's."
  [row]
  (= :unit-of-work (:kind row)))

(def ^:private run-kinds #{:session-restored :session-phoned-home :closed :reopened})

(defn ^{:malli/schema [:=> [:cat :map] :boolean]} run-record?
  "`:run-records`: whether a record says what a run did of the failures. Of an archived run every record is
   one, since the first says what the run was fired with."
  [{:keys [ws kind]}]
  (boolean (when-let [{:keys [run]} (place ws)]
             (and run (or (contains? run-kinds kind) (str/starts-with? ws "journal:"))))))

(defn ^{:malli/schema [:=> [:cat :map :map] [:sequential :map]]} said
  "`:recovery-said`: what one recovery says of the failures (`recovery/said`), with those it phoned home
   and under which source; no row of a run that is no recovery."
  [{k :ws} {:keys [opened records]}]
  (when-let [{:keys [run]} (place k)]
    (let [records (keep #(entry/record (:body %)) (sort-by :seq (vals records)))
          payload (if-let [o (workstream/only opened)]
                    (some-> (:payload o) entry/value)
                    (get-in (first records) [:from :ref]))]
      (when (recovery/recovery? payload)
        (let [{:keys [named settled closed?]} (recovery/said payload records)]
          [{:ws k :run run :named (vec (sort named)) :settled (vec (sort (if closed? named settled)))
            :phoned (vec (sort-by str (recovery/phoned (filter #(= :session-phoned-home (:kind %)) records))))}])))))

(defn ^{:malli/schema [:=> [:cat :map :map] [:sequential :map]]} named
  "`:recovery-named`: each failure named on a recovery."
  [{k :ws} {:keys [said]}]
  (for [{:keys [run named]} (vals said), f named] {:ws k :run run :failure f}))

(defn ^{:malli/schema [:=> [:cat :map :map] [:sequential :map]]} settled
  "`:recovery-settled`: each failure a recovery settled: restored or withdrawn, or named by one closed."
  [{k :ws} {:keys [said]}]
  (for [{:keys [settled]} (vals said), f settled] {:ws k :failure f}))

(defn- pairs [k phoned]
  (for [[failure source] phoned :when source] {:ws k :failure failure :source source}))

(defn ^{:malli/schema [:=> [:cat :map :map] [:sequential :map]]} phoned
  "`:recovery-phoned`: each failure a recovery phoned home, with the source of the release it named."
  [{k :ws} {:keys [said]}]
  (mapcat #(pairs k (:phoned %)) (vals said)))

;; ── what the recovery journals say ───────────────────────────────────────────

(defn ^{:malli/schema [:=> [:cat :map] :boolean]} start-record?
  "`:start-records`: whether a record is a start failure the clutch kept."
  [{:keys [ws kind]}]
  (boolean (and (= :start-failure kind) (:journal? (place ws)))))

(defn ^{:malli/schema [:=> [:cat :map] :boolean]} dismissal-record?
  "`:dismissal-records`: whether a record is a person's dismissal of a recovery."
  [{:keys [ws kind]}]
  (boolean (and (= :recovery-dismissed kind) (:journal? (place ws)))))

(defn ^{:malli/schema [:=> [:cat :map] :boolean]} kept-record?
  "`:kept-records`: whether a record is what a split kept settled or held."
  [{:keys [ws kind]}]
  (boolean (and (= :recovery-kept kind) (:journal? (place ws)))))

(defn- the-record [rows] (some-> (workstream/only rows) :body entry/record))

(defn ^{:malli/schema [:=> [:cat :map :map] [:sequential :map]]} start-failure
  "`:start-failure`: a start failure the clutch kept, with the session whose start it was. A recovery's own
   start (`recovery/own-start?`) and one of no session are no row."
  [{k :ws n :seq} {:keys [record]}]
  (when-let [{:keys [id project session] :as f} (the-record record)]
    (when (and session (not (recovery/own-start? f)))
      [{:ws k :seq n :failure id :project project :session session}])))

(defn ^{:malli/schema [:=> [:cat :map :map] [:sequential :map]]} dismissal
  "`:recovery-dismissal`: the run a person dismissed."
  [{k :ws n :seq} {:keys [record]}]
  (when-let [run (:recovery (the-record record))] [{:ws k :seq n :run run}]))

(defn ^{:malli/schema [:=> [:cat :map :map] [:sequential :map]]} dismissed
  "`:recovery-dismissed`: that a run was dismissed, in whichever project's journal."
  [{:keys [run]} {:keys [dismissals]}]
  (when (seq dismissals) [{:run run}]))

(defn ^{:malli/schema [:=> [:cat :map :map] [:sequential :map]]} kept-settled
  "`:kept-settled`: each failure a split kept settled."
  [{k :ws n :seq} {:keys [record]}]
  (for [f (distinct (:settled (the-record record)))] {:ws k :seq n :failure f}))

(defn ^{:malli/schema [:=> [:cat :map :map] [:sequential :map]]} kept-held
  "`:kept-held`: each failure a split kept held, with the source it is held under."
  [{k :ws n :seq} {:keys [record]}]
  (map #(assoc % :seq n) (pairs k (recovery/phoned (:held (the-record record))))))

;; ── what is held ─────────────────────────────────────────────────────────────

(defn ^{:malli/schema [:=> [:cat :map :map] [:sequential :map]]} failure-settled
  "`:failure-settled`: that a failure is settled, whoever says so."
  [{:keys [failure]} reads]
  (when (some seq (vals reads)) [{:failure failure}]))

(defn ^{:malli/schema [:=> [:cat :map :map] [:sequential :map]]} failure-phoned
  "`:failure-phoned`: that a failure was phoned home under a source, whoever says so."
  [gkey reads]
  (when (some seq (vals reads)) [(select-keys gkey [:failure :source])]))

(defn ^{:malli/schema [:=> [:cat :map :map] [:sequential :map]]} held-start
  "`:held-start`: that a session's failed start is owed a recovery and held."
  [gkey {:keys [held]}]
  (when (seq held) [(select-keys gkey [:project :session])]))

(defn ^{:malli/schema [:=> [:cat :map :map] [:sequential :map]]} failed-start
  "`:failed-start`: the session whose failed start a workstream's card is about."
  [{k :ws} {:keys [core]}]
  (when-let [session (:failed-session (workstream/only core))]
    [{:ws k :project (name (first (workstream/split-key k))) :session session}]))
