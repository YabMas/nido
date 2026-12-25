(ns nido.coordinator.reading.schedule
  "What a scheduled trigger's runs say of it: each run as it is shown, and whether the trigger is RED —
   its newest finished run failed. Pure over the trigger set and the runs handed in.

   A run's report is the output its Job carried, read opaquely: only its :subject and :summary are
   taken. A run whose report names no :subject is about the one its payload carries, recorded as it
   started where its trigger declares :subject.

   What a red trigger asks of the person is derived from its runs alone, so it is no longer red once a
   later run of it completes, and nothing has to be dismissed.")

(def ^:private finished #{:done :failed :cancelled})

(defn ^{:malli/schema [:=> [:cat :map] :map]}
  run-of
  "Run `r` as a row names it: its id, status, when it fired, its report's summary, and its subject:
   its report's, else the one it was started with."
  [r]
  (let [subject (some not-empty (map str [(get-in r [:output :subject]) (get-in r [:run :payload :subject])]))]
    (cond-> {:run-id   (:id r)
             :status   (:status r)
             :fired-at (get-in r [:run :fired-at])
             :instant  (get-in r [:run :payload :instant])}
      subject (assoc :subject subject)
      (get-in r [:output :summary]) (assoc :summary (str (get-in r [:output :summary]))))))

(defn ^{:malli/schema [:=> [:cat [:sequential :map] :any] [:vector :map]]}
  trigger-runs
  "The runs of the trigger named `tname` among `runs`, newest fired first, each as `run-of` names it."
  [runs tname]
  (->> runs
       (filter #(= (name tname) (str (get-in % [:run :trigger]))))
       (sort-by #(str (get-in % [:run :fired-at])) #(compare %2 %1))
       (mapv run-of)))

(defn ^{:malli/schema [:=> [:cat [:sequential :map]] [:maybe :map]]}
  redness
  "What `runs` (a trigger's, newest first) say of their trigger: nil unless its newest finished run
   failed; then that run, :failed, and the newest run that completed before it, :last-green, if any."
  [runs]
  (let [[newest & older] (drop-while #(not (finished (:status %))) runs)]
    (when (= :failed (:status newest))
      {:failed newest
       :last-green (first (filter #(= :done (:status %)) older))})))

(defn ^{:malli/schema [:=> [:cat :string :any [:sequential :map]] [:maybe :map]]}
  red-trigger
  "The trigger `tname` of `project` as red names it, over its `runs` (newest first): the failed run, its
   subject and the summary its report carries, and the subject of the newest run that completed before
   it, nil when none did. nil when the trigger is not red."
  [project tname runs]
  (when-let [{:keys [failed last-green]} (redness runs)]
    {:project       project
     :trigger       tname
     :run-id        (:run-id failed)
     :subject       (:subject failed)
     :summary       (:summary failed)
     :green-subject (:subject last-green)}))

(defn ^{:malli/schema [:=> [:cat :string [:maybe [:sequential :map]] :any] [:or [:map [:red [:vector :map]]] [:map [:unknown :string]]]]}
  red
  "{:red the scheduled triggers of `project` that are red}, each as `red-trigger` names it, or {:unknown
   why} while no trigger set is recorded for it (`recorded` nil) — never then that none is red. `runs`,
   the project's runs, may be a delay, forced only when a trigger is scheduled."
  [project recorded runs]
  (let [scheduled (filter :schedule recorded)]
    (cond
      (nil? recorded)    {:unknown "its scheduled triggers are not recorded in the core yet"}
      (empty? scheduled) {:red []}
      :else              {:red (into [] (keep #(red-trigger project (:name %) (trigger-runs (force runs) (:name %))))
                                     scheduled)})))
