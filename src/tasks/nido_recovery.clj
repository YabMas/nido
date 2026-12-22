(ns tasks.nido-recovery
  "bb nido:recovery:* — the verbs a recovery session works through: read what
   failed and restore it — and the one a person uses to dismiss a recovery that
   left its cause owed.

   A recovery lands nothing: a defect in nido's source it diagnoses leaves through
   nido:phonehome, to the mothership. Restore acts for the recovery run calling
   it: `:run <id>`, else the run the calling turn runs in (`NIDO_CORE_WORK`) —
   filed under whichever of the clutch's projects its cause's earliest failure
   was of."
  (:require
   [clojure.string :as str]
   [nido.core.client :as core]
   [nido.coordinator.report :as report]
   [nido.coordinator.lane.restore :as restore]
   [nido.coordinator.source.start-failures :as start-failures]
   [nido.platform.task-args :as task-args]
   [nido.session.failure :as failure]))

(defn- unit-of-work-key-of
  "The core key of the recovery run a verb acts for — `work:<project>/<id>` — or nil when nothing
   names one."
  [opts]
  (or (when-let [id (some-> (:run opts) str)]
        (when-let [r (some #(when (= id (:ws-id %)) %) (start-failures/recoveries))]
          (core/unit-of-work-key (:project r) id)))
      (not-empty (System/getenv "NIDO_CORE_WORK"))))

(defn- project-of-key
  "The project a UnitOfWork key `work:<project>/<id>` is filed under."
  [unit-of-work-key]
  (some-> (core/key-project (str unit-of-work-key)) keyword))

(defn- indent [s prefix]
  (->> (str/split-lines (str s)) (map #(str prefix %)) (str/join "\n")))

(defn- print-failure [f owed?]
  (println (str "\n── " (:id f) "  " (:project f) "/" (:session f)
                "  " (name (or (:verb f) :up))
                "  cause " (failure/cause f)
                (when-not owed? "  (settled)")))
  (println (str "   at      " (:at f)))
  (println (str "   origin  " (pr-str (dissoc (:origin f) :input))
                (when (-> f :origin :input) "  (carries a reply)")))
  (println (str "   opts    " (pr-str (dissoc (:opts f) :profile))))
  (doseq [{:keys [class message data]} (:error f)]
    (println (str "   error   " class ": " message))
    (when (seq data) (println (indent (pr-str data) "           "))))
  (doseq [[path text] (:logs f)]
    (println (str "   log     " path))
    (println (indent (->> (str/split-lines text) (take-last 40) (str/join "\n")) "     │ "))))

(defn- print-recoveries [recs cause]
  (let [mine (filter #(= cause (:cause %)) recs)]
    (println (str "\nEarlier recoveries of cause " cause ": " (count mine)
                  "  (" (start-failures/failed-in-a-row (start-failures/pacing-runs (vec recs) cause))
                  " ended in a row leaving it owed)"))
    (doseq [{:keys [ws-id closed runs named settled entries]} mine]
      (println (str "  run " ws-id "  "
                    (if closed (str "ended " (name (:outcome closed)) " " (:at closed)) "running")
                    "  " (name (:state (first runs)))
                    "  named " (count named) "  settled " (count settled)))
      (when-let [d (last (:session-diagnosis entries))]
        (println (str "    diagnosis: " (name (:verdict d)) " — " (:cause d))))
      (when-let [b (last (:blocker entries))]
        (println (str "    stopped for a person: " (str/join " / " (report/asked-questions b))))))))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  failures
  "bb nido:recovery:failures [:cause <key>] [:all true]
   Kept session-start failures with their evidence — the owed ones, or all of
   them — and, for a cause, the recoveries that already tried it."
  [& args]
  (let [[_ opts] (task-args/split-args args)
        ;; A cause named by the key an earlier release gave it reads as the one its failures have now.
        cause    (some-> (:cause opts) str (failure/current-cause (failure/failures)))
        recs     (start-failures/recoveries)
        ;; Settled records are opened only when asked for: the trail is never
        ;; pruned and each record carries its log tails.
        all      (if (:all opts) (failure/failures) (start-failures/undischarged-failures recs))
        owed-ids (set (map :id (start-failures/owed all recs)))
        shown    (cond->> all
                   (not (:all opts)) (filter #(owed-ids (:id %)))
                   cause             (filter #(failure/of-cause? cause %)))]
    (println (str (count shown) " failure" (when (not= 1 (count shown)) "s")
                  (if (:all opts) " kept" " owed a recovery")
                  (when cause (str " for cause " cause))))
    (doseq [f shown] (print-failure f (owed-ids (:id f))))
    (doseq [f (filter #(= :session-failure (-> % :origin :source-type)) shown)]
      (println (str "\n" (:id f) " is the start of a recovery Run: excluded from recovery.")))
    (when cause (print-recoveries recs cause))))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :int]}
  restore
  "bb nido:recovery:restore [:run <id>] — restore the owed failures of this
   recovery run's cause, and record what became of each on the run. Exits 1 on a
   refusal or when a failure was not restored."
  [& args]
  (let [[_ opts] (task-args/split-args args)
        unit-of-work-key  (unit-of-work-key-of opts)]
    (if-not unit-of-work-key
      (do (println "restore REFUSED · no recovery run: pass :run <id>, or call it from the run's own turn")
          1)
      (try
        (let [{:keys [outcomes settled?]} (restore/restore! (project-of-key unit-of-work-key) unit-of-work-key)]
          (if (empty? outcomes)
            (println "restore · nothing owed for this cause")
            (doseq [{:keys [failure outcome continuation failure-left note]} outcomes]
              (println (str "restore · " failure " " (name outcome)
                            (when continuation (str " → " (pr-str continuation)))
                            (when failure-left (str " · its attempt kept " failure-left))
                            (when note (str " · " note))))))
          (println (if settled?
                     "restore · settled: nothing of this cause is owed any more"
                     "restore · something of this cause is still owed"))
          (if (some #(= :not-restored (:outcome %)) outcomes) 1 0))
        (catch clojure.lang.ExceptionInfo e
          (println (str "restore REFUSED · " (ex-message e)))
          1)))))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :int]}
  dismiss
  "bb nido:recovery:dismiss :run <id> [:note \"…\"] — a person dismisses a recovery run that is
   over and left its cause owed: what it named is settled without being restored, and stops being
   retried. Exits 1 on a refusal."
  [& args]
  (let [[_ opts] (task-args/split-args args)
        run-id   (some-> (:run opts) str)]
    (if-not run-id
      (do (println "dismiss REFUSED · name the recovery run: :run <id>") 1)
      (try
        (let [project (or (some #(when (= run-id (:ws-id %)) (:project %)) (start-failures/recoveries)) :nido)
              {:keys [settles]} (restore/dismiss! project run-id (some-> (:note opts) str))]
          (println (str "dismiss · " run-id " dismissed · settles " (count settles) " failure"
                        (when (not= 1 (count settles)) "s")
                        (when (seq settles) (str ": " (str/join ", " settles)))))
          0)
        (catch clojure.lang.ExceptionInfo e
          (println (str "dismiss REFUSED · " (ex-message e)))
          1)))))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  restore-cmd [& args] (System/exit (apply restore args)))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  dismiss-cmd [& args] (System/exit (apply dismiss args)))
