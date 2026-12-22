(ns nido.coordinator.source.start-failures
  "The :session-failure source: kept session-start failures nothing has recovered
   yet, one arrival per cause.

   An arrival rather than a direct fire from where the start failed, because the
   session substrate cannot reach the queue, and because one cause failing five
   sessions is one thing to recover, not five.

   A RECOVERY is one run of the recovery trigger, and what it records is what that run did: its
   diagnosis, each restore's outcomes, a blocker, a landing. A recovery from before runs is read
   as one (`records/holders`).

   OWED IS DERIVED on every poll, never stored: a failure stops being owed when a recovery records
   it :restored or :withdrawn, or when a recovery that named it closed — a `:closed` record, which
   only a recovery from before runs holds, or a person's dismissal of the run in the project's
   recovery journal (`journal-name`). A run that ends without settling what it was fired for leaves
   it owed, as a recovery that dies does, until a person dismisses it.

   ONE RECOVERY OF A CAUSE AT A TIME, across refs: this source emits nothing for a cause while a
   recovery run of it is starting or running. The event's id is keyed by the cause, its earliest
   owed failure and how many recovery runs the cause has had, so the core answers a fire
   re-emitted while one is being started, and a retry after a run ended is a new run.

   PACED PER CAUSE, not braked per trigger: one cause whose recovery keeps failing would otherwise
   silence the recovery of every other. After k consecutive recovery runs of a cause that ended
   without settling it, the cause waits one poll interval doubled k-1 times, capped at the
   source's :ceiling, from when the last of them last recorded anything.

   THE CLUTCH'S, not a project's. Every clutch's intake host runs this source once, for its built-in
   recovery trigger, over the kept failures and recoveries of all the clutch's registered projects;
   each event names the project of its cause's earliest owed failure, which its run is filed under.
   A failure a split left in this clutch settled (`keep-settled!`) reads as settled by one closed
   recovery, whatever became of the runs that settled it, and one held by a recovery in another
   clutch (`keep-held!`) as held by that recovery, whatever became of the run that recorded the
   hold. What a split keeps is read from the core: a :recovery-kept record on the failure's
   project's recovery journal, which the intake host records from the file the split hands it
   (`record-kept!`).

   HELD PER RELEASE. A recovery that phones a defect in nido's source home records first, on its
   run, a :session-phoned-home naming the cause's owed failures, the release its clutch runs and
   the defect with the id it is sent under (lane-restore's phone-home!); a cause whose owed
   failures are all named by such a record under the release the clutch runs now emits nothing
   until the clutch runs another, so one defect is phoned home once per release rather than on
   every delay. Only that record holds a cause: a diagnosis is not a hand-off, and the record's id
   is what lets a hand-off a crash cut short be made again (hand-off-phoned-home!)."
  (:require
   [babashka.fs :as fs]
   [clojure.edn :as edn]
   [clojure.string :as str]
   [nido.coordinator.record.clock :as clock]
   [nido.coordinator.record.records :as records]
   [nido.coordinator.source.registry :as sources]
   [nido.platform.core :as core]
   [nido.platform.project :as project]
   [nido.session.failure :as failure]))

(def adapter
  "The `:adapter` a recovery fire's payload carries, which is what makes a run a recovery."
  :session-recovery)

(def ^{:doc "The name of a project's recovery journal: the start failures the clutch kept for it
             (:start-failure), and what people decided about recovery runs that are over."}
  journal-name "recovery")

(defn- clutch-projects
  "The clutch's registered projects, as the keywords records are read under."
  []
  (mapv keyword (keys (project/list-projects))))

(defn- dismissals
  "The :recovery-dismissed record of each recovery run a person dismissed, by run id, in the
   recovery journal of any of the clutch's projects — the one each run is filed under."
  []
  (into {} (comp (mapcat #(records/journal-records % journal-name))
                 (filter #(= :recovery-dismissed (:kind %)))
                 (map (juxt :recovery identity)))
        (clutch-projects)))

(defn- kept-settled-file []
  (str (fs/path (core/nido-home) "state" "recovery-kept-settled.edn")))

(defn- kept-file
  "What the kept file `f` holds, or `empty` when there is none."
  [f empty]
  (or (when (fs/exists? f) (into empty (edn/read-string (slurp f)))) empty))

(defn- write-kept! [f v]
  (fs/create-dirs (fs/parent f))
  (spit (str f ".tmp") (pr-str v))
  (fs/move (str f ".tmp") f {:replace-existing true :atomic-move true}))

(defn ^{:malli/schema [:=> [:cat [:set :string]] :any]}
  keep-settled!
  "Keep the failures `failure-ids` settled in the current clutch, whatever becomes of the
   recoveries that settled them: what nido:clutch:split calls for the kept failures it leaves
   settled in the source clutch, before it moves the runs and journals of the projects it moves.
   No core serves the clutch while it splits, so they are handed to the core through a file in the
   home, which the intake host records once it runs (`record-kept!`)."
  [failure-ids]
  (let [f (kept-settled-file)]
    (write-kept! f (into (sorted-set) (into (kept-file f #{}) failure-ids)))
    nil))

(defn- kept-held-file []
  (str (fs/path (core/nido-home) "state" "recovery-kept-held.edn")))

(defn ^{:malli/schema [:=> [:cat [:sequential :map]] :any]}
  keep-held!
  "Keep the :session-phoned-home records `phoned` in the current clutch, whatever becomes of the
   recoveries that recorded them, so each failure they name stays held under its release: what
   nido:clutch:split calls in the source clutch, before it moves anything, for the records of the
   recoveries it moves narrowed to the failures it leaves there, and in the new clutch for the
   records of the recoveries it leaves narrowed to the failures it moves. Handed to the core as
   `keep-settled!` hands its failures."
  [phoned]
  (let [f (kept-held-file)]
    (write-kept! f (vec (distinct (into (kept-file f []) phoned))))
    nil))

(defn- kept-records
  "The :recovery-kept records of every recovery journal of the clutch's projects: what a split
   kept settled or held in this clutch, as the core holds it."
  []
  (into [] (comp (mapcat #(records/journal-records % journal-name))
                 (filter #(= :recovery-kept (:kind %))))
        (clutch-projects)))

(defn- kept-settled
  "The failures a split kept settled in this clutch."
  [kept]
  (into #{} (mapcat :settled) kept))

(defn- kept-held
  "The :session-phoned-home records a split kept in this clutch for the failures it holds whose
   recovery is in another."
  [kept]
  (into [] (comp (mapcat :held) (distinct)) kept))

(defn ^{:malli/schema [:=> [:cat :string] [:maybe :int]]}
  duration-ms
  "\"90s\" \"2m\" \"1h\" \"1d\" as milliseconds, or nil."
  [s]
  (when-let [[_ n u] (re-matches #"(\d+)\s*([smhd])" (str s))]
    (* (parse-long n) (case u "s" 1000 "m" 60000 "h" 3600000 "d" 86400000))))

(def ^:private default-pacing
  {:poll-ms    (* 2 60000)
   :ceiling-ms (* 24 3600000)})

(defn ^{:malli/schema [:=> [:cat [:maybe :map]] :map]}
  pacing
  "The pacing a :session-failure source config declares — its poll interval and
   ceiling in milliseconds — with the source's defaults where it declares none."
  [source-config]
  {:poll-ms    (or (duration-ms (:poll source-config)) (:poll-ms default-pacing))
   :ceiling-ms (or (duration-ms (:ceiling source-config)) (:ceiling-ms default-pacing))})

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

(declare recoveries*)

(defn ^{:malli/schema [:=> [:cat] [:vector :map]]}
  recoveries
  "Every recovery of the current clutch as data the rest of this namespace decides on, oldest
   first — one per recovery run filed under any of its registered projects: its cause (under the
   key failure's `cause` answers now, though its payload carry an earlier release's), whether and
   when it ended, the failures named on it, those it settled — every one it named, once it closed or
   a person dismissed it — the record of that dismissal under :dismissed, nil when nobody did —
   its runs, and its records under `:entries` by kind. The failures a split
   kept settled here (`keep-settled!`) are answered as one closed recovery with no runs, naming and
   settling them, and holding what it kept held here (`keep-held!`) as its :session-phoned-home
   records. Throws when the core is unreachable."
  []
  (recoveries* true))

(defn ^{:malli/schema [:=> [:cat] [:vector :map]]}
  recoveries-in-core
  "Every recovery as `recoveries` answers it, read from the core alone: without its :cause, which
   for a recovery fired under a key an earlier release gave is found only by opening the kept
   failures. What a reader of what is settled and held reads — the failure gate — so that it reads
   no file."
  []
  (recoveries* false))

(defn- recoveries*
  "`recoveries`, with each recovery's :cause when `causes?`."
  [causes?]
  (let [rs      (->> (clutch-projects)
                     (mapcat (fn [p] (map #(assoc % :project p) (records/holders p))))
                     (filter #(= adapter (keyword (-> % :run :payload :adapter))))
                     (sort-by #(str (-> % :run :fired-at))))
        settled (into #{} (mapcat (comp settled-by :records)) rs)
        gone    (dismissals)
        k-recs  (kept-records)
        kept    (kept-settled k-recs)
        holds   (kept-held k-recs)
        ;; Read only when a recovery names its cause by a key an earlier release gave it.
        kept-fs (delay (failure/failures))]
    (cond->
     (vec
      (for [{:keys [id records] :as r} rs
            :let [payload (-> r :run :payload)
                  named   (-> (set (split-ids (:failures payload)))
                              (into (some-> (first-named (:id payload)) vector))
                              (into (map :failure) (outcomes-of records)))
                  dropped (contains? gone id)
                  closed  (or dropped (closed? records))
                  mine    (if closed named (settled-by records))
                  state   (run-state r (every? (into settled mine) named))
                  fired   (-> r :run :fired-at)
                  last-at (or (some :at (reverse records)) fired)]]
        {:ws-id    id
         :project  (:project r)
         :cause    (when causes?
                     (let [c (str (or (:cause payload) (cause-of-ref (:id payload))))]
                       (if (str/starts-with? c "cause-") c (failure/current-cause c @kept-fs))))
         :closed   (when-not (#{:queued :running} state)
                     ;; Dismissed, it closed when the person said so, not when its run stopped.
                     {:at (or (:at (gone id)) last-at)
                      :outcome (or (when dropped :dismissed)
                                   (when closed (some #(when (= :closed (:kind %)) (:outcome %)) (rseq records)))
                                   (if (= :done state) :done :dropped))})
         :dismissed (gone id)
         :named    named
         :settled  mine
         :runs     [{:id id :state state :event-payload payload :error (:detail r)
                     :state-history [{:at fired :state :queued} {:at last-at :state state}]}]
         :entries  (group-by :kind records)}))
      (or (seq kept) (seq holds))
      (conj {:ws-id "kept-settled" :cause "" :closed {:at nil :outcome :kept-settled}
             :named kept :settled kept :runs []
             :entries (if (seq holds) {:session-phoned-home holds} {})}))))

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

(defn- phoned-home
  "The failures recoveries recorded phoned home as a nido-source defect, as [failure source]
   pairs: one for each failure a :session-phoned-home names, under its :release's source
   (`release-source`) — every source any record names a failure under, not one per failure.
   Nothing else — a :nido-defect diagnosis included — says a defect was handed off."
  [recoveries]
  (into #{} (for [r recoveries
                  p (get-in r [:entries :session-phoned-home])
                  f (:failures p)]
              [f (release-source (:release p))])))

(defn ^{:malli/schema [:=> [:cat [:vector :map] [:sequential :string] [:maybe :string]] [:set :string]]}
  held
  "Which of failures `ids` are held under `release`, the release the clutch runs now: those any
   recovery's :session-phoned-home names under a release built from the same source
   (`release-source`), whatever other records name them under others; none when no release runs. A held failure is not restored, whatever else its
   cause owes, until the clutch runs another release."
  [recoveries ids release]
  (let [phoned (phoned-home recoveries)]
    (if release (into #{} (filter #(contains? phoned [% (release-source release)])) ids) #{})))

(defn ^{:malli/schema [:=> [:cat [:vector :map] [:sequential :string] [:maybe :string]] :boolean]}
  held?
  "Whether failures `ids` are all held under `release` (`held`), and there are some: a cause whose
   owed failures all are is not recovered by this source."
  [recoveries ids release]
  (boolean (and (seq ids) (= (count (distinct ids)) (count (held recoveries ids release))))))

(defn ^{:malli/schema [:=> [:cat] [:maybe :string]]}
  running-release
  "The release the clutch runs now, as its core recorded it when it last started
   (`nido.core.domain/release-stream`), or nil when no core recorded one."
  []
  (records/running-release))

(declare innermost-message)

(defn- client-unavailable?
  "Whether `e` says the core could not be reached — a pass to try again, not a refusal."
  [e]
  (boolean (some #(= :unreachable (:core (ex-data %))) (take-while some? (iterate ex-cause e)))))

(defn- start-failure-record
  "Kept failure `f` as the :start-failure record the core holds of it (report/StartFailure), or nil
   when it names no project to file it under."
  [f]
  (when-let [p (some-> (:project f) name not-empty)]
    (cond-> {:kind :start-failure :id (:id f) :failed-at (str (:at f)) :project p}
      (:session f)          (assoc :session (str (:session f)))
      (keyword? (:verb f))  (assoc :verb (:verb f))
      (map? (:origin f))    (assoc :origin (:origin f))
      :always               (assoc :cause (failure/cause f) :message (innermost-message f)))))

(defn ^{:malli/schema [:=> [:cat] [:vector :map]]}
  kept-index
  "Every start failure the core holds for the clutch's projects (:start-failure records), oldest
   first: what a reader that must be told when one is kept reads, instead of listing the kept
   failures' files."
  []
  (->> (clutch-projects)
       (mapcat #(records/journal-records % journal-name))
       (filter #(= :start-failure (:kind %)))
       (sort-by :id)
       vec))

(defonce ^{:private true :doc "The kept failures this process has seen the core hold."} recorded (atom #{}))

(defonce ^{:private true
           :doc "The kept failures this process will never record — unreadable, of no project of
                 the clutch's, or refused by their kind's schema — each passed over until it
                 restarts."}
  unrecordable
  (atom #{}))

(defonce ^{:private true :doc "The kept failures the core refused for now, said once each."}
  refused
  (atom #{}))

(defn- unrecordable! [id why]
  (swap! unrecordable conj id)
  (binding [*out* *err*] (println "nido start-failures: not recording" id "—" why)))

(defn ^{:malli/schema [:=> [:cat] [:vector :string]]}
  observe!
  "Record in the core every kept failure it does not hold yet, each once, on its project's recovery
   journal; answers the ids it recorded. The process whose start failed keeps the failure in a
   file, and may not reach the core (a session band reaches no core); this one, which watches
   what is kept, records it. While the core is away nothing is recorded and the next call tries
   again; one the core refuses for now is tried again on every call and said once; a failure that
   does not read, or that its kind's schema refuses, is said once and not tried again by this
   process, and one of a project the clutch does not hold is passed over. Cheap when
   nothing is new: the kept ids are listed, and only an id this process has not seen recorded or
   passed over reads anything more."
  []
  (let [fresh (remove #(or (@recorded %) (@unrecordable %)) (failure/ids))]
    (if (empty? fresh)
      []
      (if-let [held (try (into #{} (map :id) (kept-index))
                         (catch Exception e (when-not (client-unavailable? e) (throw e))))]
       (let [mine? (into #{} (map name) (clutch-projects))]
        (swap! recorded into held)
        (into []
              (keep (fn [id]
                      (when-not (held id)
                        (let [r (some-> (failure/failure id) start-failure-record)]
                          (cond
                            (nil? r)                (unrecordable! id "it does not read, or names no project")
                            ;; left behind by a split, settled: another clutch's to recover
                            (not (mine? (:project r))) (do (swap! unrecordable conj id) nil)
                            :else
                            (try
                              (let [appended (records/decide-and-append!
                                              (records/journal (keyword (:project r)) journal-name)
                                              (fn [rs] (if (some #(and (= :start-failure (:kind %)) (= id (:id %))) rs)
                                                         {:answer nil}
                                                         {:append r :then id})))]
                                (swap! recorded conj id)
                                appended)
                              (catch Exception e
                                (cond
                                  ;; the core is away: tried again on the next pass
                                  (client-unavailable? e) nil
                                  ;; its kind's schema refuses it: no pass will do otherwise
                                  (:explain (ex-data e)) (unrecordable! id (ex-message e))
                                  ;; refused for now (a writer timing out, appends racing): tried
                                  ;; again on every pass, said once
                                  :else (do (when-not (@refused id)
                                              (swap! refused conj id)
                                              (binding [*out* *err*]
                                                (println "nido start-failures: could not record" id
                                                         "yet —" (ex-message e) "— trying again")))
                                            nil)))))))))
              fresh))
       ;; the core is away (a release swapping): looked at again on the next pass
       []))))

(defn- failure-projects
  "Failure id → the name of the clutch's project it is kept under, for each of `ids` the core's
   index names (`kept-index`), else whose kept failure names one; an id of no project of the
   clutch's is left out — it is never owed here."
  [ids]
  (let [mine? (into #{} (map name) (clutch-projects))
        index (into {} (map (juxt :id :project)) (kept-index))]
    (into {} (keep (fn [id]
                     (let [p (or (get index id) (some-> (failure/failure id) :project name))]
                       (when (mine? p) [id p]))))
          (distinct ids))))

(defn- kept-key
  "The key a :recovery-kept record is recorded under: the digest of what it keeps, so the same
   hand-off recorded again — a pass cut short before the files were set aside — is the same key."
  [r]
  (let [d (.digest (java.security.MessageDigest/getInstance "SHA-256")
                   (.getBytes (pr-str (into (sorted-map) (dissoc r :key))) "UTF-8"))]
    (subs (apply str (map #(format "%02x" (bit-and % 0xff)) d)) 0 24)))

(defn- kept-by-project
  "What the kept failures `settled` and the :session-phoned-home records `held` amount to per
   project, as the :recovery-kept record each project's recovery journal takes: the failures of
   that project, and each record narrowed to them."
  [settled held]
  (let [proj (failure-projects (concat settled (mapcat :failures held)))
        settled-of (group-by proj (filter proj settled))
        held-of (apply merge-with into {}
                       (for [r held
                             [p fs] (group-by proj (filter proj (:failures r)))]
                         {p [(assoc (select-keys r [:release :defect]) :failures (vec fs))]}))]
    (into {} (for [p (distinct (concat (keys settled-of) (keys held-of)))
                   :let [r (cond-> {:kind :recovery-kept}
                             (seq (settled-of p)) (assoc :settled (vec (sort (distinct (settled-of p)))))
                             (seq (held-of p))    (assoc :held (vec (distinct (held-of p)))))]]
               [p (assoc r :key (kept-key r))]))))

(defn ^{:malli/schema [:=> [:cat] [:maybe :int]]}
  record-kept!
  "Record in the core what a split handed this clutch to keep (`keep-settled!`, `keep-held!`) — and,
   the first time a release with this runs, what an earlier release kept in the same files — as a
   :recovery-kept record on each failure's project's recovery journal, then set the files aside
   (`<file>.recorded-<ms>`, never deleted), so nothing reads them again. Each record is keyed by
   the digest of what it keeps, and a journal already holding its key takes none, so a pass cut
   short before the files were set aside records nothing twice. Answers
   how many projects took one, or nil when there was nothing to record or the core is away."
  []
  (let [files (filter fs/exists? [(kept-settled-file) (kept-held-file)])]
    (when (seq files)
      (try
        (let [by-p (kept-by-project (kept-file (kept-settled-file) #{}) (kept-file (kept-held-file) []))]
          (doseq [[p r] by-p]
            (records/decide-and-append!
             (records/journal (keyword p) journal-name)
             (fn [rs] (if (some #(and (= :recovery-kept (:kind %)) (= (:key r) (:key %))) rs)
                        {:answer nil}
                        {:append r :then p}))))
          (doseq [f files]
            (fs/move f (str f ".recorded-" (System/currentTimeMillis)) {:replace-existing true}))
          (count by-p))
        (catch Exception e
          (if (client-unavailable? e) nil (throw e)))))))

(defn- fired-by-this-source? [f]
  (= :session-failure (-> f :origin :source-type)))

(defn ^{:malli/schema [:=> [:cat [:vector :map]] [:set :string]]}
  discharged-ids
  "The ids of every failure settled, and never owed again: recorded :restored or :withdrawn by a
   recovery, or named by one that closed. Known from the recoveries alone, which is what lets a
   reader skip those records without opening them."
  [recoveries]
  (into #{} (mapcat :settled) recoveries))

(defn ^{:malli/schema [:=> [:cat [:vector :map] [:vector :map]] [:vector :map]]}
  owed
  "The failures still owed a recovery: not settled (`discharged-ids`), and not the start of a
   recovery Run from before runs — a recovery whose own session cannot start is nothing another
   recovery could fix."
  [failures recoveries]
  (let [discharged (discharged-ids recoveries)]
    (vec (remove #(or (discharged (:id %)) (fired-by-this-source? %)) failures))))

(defn ^{:malli/schema [:=> [:cat [:vector :map]] [:vector :map]]}
  undischarged-failures
  "Every kept failure the core holds and no recovery settled, each read whole from where it was
   kept — the only records `owed` can keep. Settled failures, which are nearly all of them once
   recovery has run a while, are never opened."
  [recoveries]
  (let [discharged (discharged-ids recoveries)]
    (vec (keep failure/failure (remove discharged (map :id (kept-index)))))))

(defn ^{:malli/schema [:=> [:cat [:vector :map]] [:vector :map]]}
  owed-index
  "The :start-failure records of the failures still owed a recovery, as the core holds them — what
   `owed` keeps, read from the core alone: a surface reading it is told when one is kept or
   settled."
  [recoveries]
  (let [discharged (discharged-ids recoveries)]
    (vec (remove #(or (discharged (:id %)) (fired-by-this-source? %)) (kept-index)))))

(defn ^{:malli/schema [:=> [:cat [:vector :map] :string] :boolean]}
  in-flight?
  "Whether a recovery of `cause` is in flight: a recovery run of it starting or running."
  [recoveries cause]
  (boolean
   (some (fn [{:keys [runs] :as r}]
           (and (= cause (:cause r)) (some #(#{:queued :running} (:state %)) runs)))
         recoveries)))

(defn- ended-at [run]
  (some-> run :state-history last :at java.time.Instant/parse))

(defn ^{:malli/schema [:=> [:cat [:vector :map]] :int]}
  failed-in-a-row
  "How many of a cause's recovery runs, oldest first, ended leaving it owed — failed, or stopped
   for a person — at the end of the list."
  [runs]
  (count (take-while #(#{:failed :awaiting-review} (:state %)) (reverse runs))))

(defn ^{:malli/schema [:=> [:cat [:vector :map] :string] [:vector :map]]}
  pacing-runs
  "The runs that pace `cause`, oldest first: every recovery run of it. A run that settled the cause
   ends the streak before it, so a cause recurring long after is not held back by what failed then."
  [recoveries cause]
  (->> recoveries
       (filter #(= cause (:cause %)))
       (mapcat :runs)
       (sort-by #(str (-> % :state-history first :at)))
       vec))

(defn ^{:malli/schema [:=> [:cat [:vector :map] :map] :any]}
  due-at
  "When a cause may next be recovered, given its recovery runs (`pacing-runs`), oldest first, as an
   Instant — or nil when it may be recovered at any
   time, because the latest did not fail or its end time is unreadable. After k
   consecutive failures it is the last one's end plus one poll interval doubled
   k-1 times, capped at the ceiling."
  [runs {:keys [poll-ms ceiling-ms]}]
  (let [k (failed-in-a-row runs)]
    (when (pos? k)
      (when-let [since (ended-at (last runs))]
        (.plusMillis ^java.time.Instant since
                     (min ceiling-ms (* poll-ms (bit-shift-left 1 (min 40 (dec k))))))))))

(defn ^{:malli/schema [:=> [:cat [:vector :map] :any :map] :boolean]}
  due?
  "Whether a cause may be recovered at `now`: when due-at is nil or not after it."
  [runs now pacing]
  (let [at (due-at runs pacing)]
    (or (nil? at) (not (.isAfter ^java.time.Instant at ^java.time.Instant now)))))

(defn- innermost-message [f]
  (let [msgs (keep #(not-empty (:message %)) (:error f))]
    (or (last msgs) (-> f :error first :class) "")))

(defn- clamp [s n]
  (let [s (str s)] (if (> (count s) n) (str (subs s 0 n) "…") s)))

(defn ^{:malli/schema [:=> [:cat [:vector :map] [:vector :map] :any :map] [:vector :map]]}
  recovery-events
  "One event per cause among the owed failures that is neither in flight nor
   waiting out its delay, nor held — every owed failure of it recorded phoned home under the
   pacing's :release, the release the clutch runs now — naming every owed failure of the cause, under an id
   keyed by the cause, its earliest owed failure and — once it has had any — how
   many recovery runs it has had, `<cause>@<failure>#<n>`."
  [owed-failures recoveries now {:keys [release] :as pacing}]
  (vec
   (for [[cause fs] (group-by failure/cause owed-failures)
         :let  [fs      (sort-by :id fs)
                first-f (first fs)
                tried   (count (filter #(= cause (:cause %)) recoveries))]
         :when (and (not (in-flight? recoveries cause))
                    (due? (pacing-runs recoveries cause) now pacing)
                    ;; held: every owed failure of it phoned home under the release running now
                    (not (held? recoveries (map :id fs) release)))]
     {:kind     "start-failures"
      :adapter  adapter
      :id       (cond-> (str cause "@" (:id first-f)) (pos? tried) (str "#" tried))
      :title    (clamp (str "recover " (:project first-f) "/" (:session first-f) ": "
                            (innermost-message first-f))
                       100)
      :cause    cause
      :project  (str (:project first-f))
      :session  (str (:session first-f))
      :message  (clamp (innermost-message first-f) 400)
      :failures (str/join "," (map :id fs))
      :count    (str (count fs))})))

(defn ^{:malli/schema [:=> [:cat] [:vector :map]]}
  owed-failures
  "The failures the current clutch's recoveries still owe, read from disk now."
  []
  (let [recs (recoveries)]
    (owed (undischarged-failures recs) recs)))

(defn ^{:malli/schema [:=> [:cat] [:maybe :keyword]]}
  waiting-on
  "What a poll must wait for before it can tell what is owed and held, or nil: :kept-import while
   a split's hand-off files are not yet recorded in the core (`record-kept!`) — a failure they
   settle or hold would otherwise read owed — and :running-release while the core has recorded no
   release, under which no hold can be told. Absence is never read as nothing settled or held."
  []
  (cond
    (some fs/exists? [(kept-settled-file) (kept-held-file)]) :kept-import
    (nil? (running-release))                                 :running-release))

(defn- poll-owed!
  "One poll over what is settled and held as the core holds it: emit the events of the causes that
   may be recovered now, and answer the state to persist."
  [source-config emit-fn]
  (let [recs       (recoveries)
        owed-fs    (owed (undischarged-failures recs) recs)
        now        (java.time.Instant/now)
        events     (recovery-events owed-fs recs now
                                    (assoc (pacing source-config) :release (running-release)))]
    (doseq [e events] (emit-fn e))
    {:type             :session-failure
     :source-config    source-config
     :last-polled-at   (clock/now-iso)
     :last-poll-result :ok
     :owed             (count owed-fs)
     :emitted          (mapv :id events)}))

(defn ^{:malli/schema [:=> [:cat :map :any] :map]}
  poll-once!
  "One poll: derive the owed failures, emit the events of the causes that may be
   recovered now, and return the state to persist. While what is settled and held cannot be told
   (`waiting-on`) it emits nothing and says what it waits on."
  [source-config emit-fn]
  (if-let [w (waiting-on)]
    {:type             :session-failure
     :source-config    source-config
     :last-polled-at   (clock/now-iso)
     :last-poll-result :ok
     :waiting-on       w
     :emitted          []}
    (poll-owed! source-config emit-fn)))

(defn ^{:malli/schema [:function [:=> [:cat :map :any] :map] [:=> [:cat :map :any :map] :map]]}
  start-instance!
  "Start one instance on `deliver`: a poller of its own (`sources/poller`) runs `poll-once!`."
  ([source-config deliver] (start-instance! source-config deliver {}))
  ([source-config deliver opts]
   (let [emit (fn [p] (deliver {:type :session-failure :source-config source-config :event-id (:id p) :payload p}))]
     (sources/poller source-config (fn [_] {:result :ok :state (poll-once! source-config emit)}) opts))))

(def events
  "What this source delivers: one variant, a due cause of kept start failures."
  [:map [:kind [:= "start-failures"]] [:adapter [:= adapter]] [:id :string]
   [:title :string] [:cause :string] [:project :string] [:session :string]
   [:message :string] [:failures :string] [:count :string]])

(defn ^{:malli/schema [:=> [:cat] :any]}
  register! []
  (sources/register-source!
   {:clutch-wide? true
    :type   :session-failure
    :schema [:map
             [:type    [:= :session-failure]]
             [:project {:optional true} keyword?]
             [:poll    {:optional true} string?]
             [:ceiling {:optional true} string?]]
    :events events
    :start! start-instance!}))
