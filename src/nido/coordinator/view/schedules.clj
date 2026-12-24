(ns nido.coordinator.view.schedules
  "Every trigger whose source is a :schedule, as the person reads it: its cadence and missed-fire
   policy, whether it is enabled, paused, halted or a dry run, the next instant it will fire, and
   its runs' outcomes — read from the trigger configuration (`triggers/effective`, the built-ins
   among them), the schedule source's persisted state and the runs the core holds for the trigger.
   Pure read model: it writes nothing.

   A run's report is the output its Job's newest ended Attempt carried, whether it completed or
   failed — a command's NIDO-REPORT — read opaquely: only its :subject and :summary are shown. A
   run whose report names no :subject is about the one its payload carries, recorded as it started
   where its trigger declares :subject.

   A scheduled trigger is RED when its newest finished run failed. What a red trigger asks of the
   person is derived from its runs alone: the subject its failed run reported, and the subject of
   its newest run that completed before it, if any. It is no longer red once a later run of it
   completes, so nothing has to be dismissed. Which triggers a project has scheduled, `red` reads
   from what the intake host recorded in the core, and says when nothing is recorded."
  (:require
   [nido.coordinator.daemon.breakers :as breakers]
   [nido.coordinator.daemon.halt :as halt]
   [nido.coordinator.record.clock :as clock]
   [nido.coordinator.record.records :as records]
   [nido.coordinator.record.triggers :as triggers]
   [nido.coordinator.source.registry :as sources]
   [nido.coordinator.source.schedule :as schedule]
   [nido.coordinator.source.state :as sst]
   [nido.platform.project :as project]))

(def ^:private finished #{:done :failed :cancelled})

(defn- scheduled-triggers [p]
  (filterv #(= :schedule (-> % :source :type)) (triggers/effective p)))

(defn- source-config
  "The source config the intake host starts `trigger`'s instance on, in `p`: its :source, tagged
   with its project."
  [p trigger]
  (assoc (:source trigger) :project p))

(defn- run-of
  "One run as a row names it: its id, status, when it fired, its report's summary, and its subject:
   its report's, else the one it was started with."
  [r]
  (let [subject (some not-empty (map str [(get-in r [:output :subject]) (get-in r [:run :payload :subject])]))]
    (cond-> {:run-id   (:id r)
             :status   (:status r)
             :fired-at (get-in r [:run :fired-at])
             :instant  (get-in r [:run :payload :instant])}
      subject (assoc :subject subject)
      (get-in r [:output :summary]) (assoc :summary (str (get-in r [:output :summary]))))))

(defn- trigger-runs
  "The runs of trigger `tname` among `runs`, newest fired first."
  [runs tname]
  (->> runs
       (filter #(= (name tname) (str (get-in % [:run :trigger]))))
       (sort-by #(str (get-in % [:run :fired-at])) #(compare %2 %1))
       (mapv run-of)))

(defn- redness
  "What `runs` (newest first) say of their trigger: nil unless its newest finished run failed; then
   the failed run and the newest run that completed before it, if any."
  [runs]
  (let [[newest & older] (drop-while #(not (finished (:status %))) runs)]
    (when (= :failed (:status newest))
      {:failed newest
       :last-green (first (filter #(= :done (:status %)) older))})))

(defn- row
  "A scheduled trigger of `p` as a row, over `runs` of the project and the halt."
  [p trigger runs halted?]
  (let [src   (:source trigger)
        state (sst/read-state (sources/state-key (source-config p trigger)))
        now   (clock/now-iso)
        rs    (trigger-runs runs (:name trigger))
        red   (redness rs)]
    {:project     (name p)
     :trigger     (name (:name trigger))
     :cadence     (select-keys src [:at :on :every :zone])
     :missed      (or (:missed src) :catch-up)
     :enabled?    (not (false? (:enabled? trigger)))
     :paused?     (breakers/tripped? p (:name trigger))
     :halted?     halted?
     :dry-run?    (boolean (:dry-run? trigger))
     :next        (schedule/next-instant src (or (:cursor state) now))
     :last-fired  (:last-fired state)
     :missed-instants (vec (:missed state))
     :last        (first rs)
     :last-done   (first (filter #(= :done (:status %)) rs))
     :red?        (some? red)
     :red         red}))

(defn ^{:malli/schema [:=> [:cat] [:map [:schedules [:vector :map]] [:unavailable [:map-of :string :string]]]]}
  schedules
  "Every scheduled trigger of every registered project, one row each: its cadence and policy, its
   switches, its next fire (the instant `schedule/next-instant` names after its source's cursor, or
   after now before its first poll), its newest run with its status and reported subject, the
   instants recorded missed since its last fire, its newest completed run, and whether it is red.
   A project whose runs the core cannot answer for is named in :unavailable with why, never shown
   as having nothing scheduled."
  []
  (let [halted? (boolean (halt/read-halt-info))]
    (reduce (fn [acc p]
              (let [ts (try (scheduled-triggers p) (catch Throwable t t))]
                (cond
                  (instance? Throwable ts)
                  (assoc-in acc [:unavailable (name p)] (or (ex-message ts) (str ts)))
                  (empty? ts) acc
                  :else
                  (try (let [runs (records/runs p)]
                         (update acc :schedules into (map #(row p % runs halted?)) ts))
                       (catch Throwable t
                         (assoc-in acc [:unavailable (name p)] (or (ex-message t) (str t))))))))
            {:schedules [] :unavailable {}}
            (sort (map keyword (keys (project/list-projects)))))))

(defn ^{:malli/schema [:=> [:cat :project/id] [:or [:map [:red [:vector :map]]] [:map [:unknown :string]]]]}
  red
  "{:red the scheduled triggers of `project` that are red}, or {:unknown why} while the core holds
   no trigger set for it (`records/project-triggers`) — never then that none is red. One is red
   when its newest finished run failed, and is given as {:project :trigger :run-id :subject :summary :green-subject}: the failed run, its subject and
   the summary its report carries, and the subject of its newest run that completed before it, nil when
   none did. Throws when the core cannot answer for the project's runs."
  [project]
  (let [recorded (records/project-triggers project)
        ts       (filter :schedule recorded)]
    (cond
      (nil? recorded) {:unknown "its scheduled triggers are not recorded in the core yet"}
      (empty? ts)     {:red []}
      :else
      (let [runs (records/runs project)]
        {:red (vec (for [t ts
                         :let [{:keys [failed last-green]} (redness (trigger-runs runs (:name t)))]
                         :when failed]
                     {:project       (name project)
                      :trigger       (:name t)
                      :run-id        (:run-id failed)
                      :subject       (:subject failed)
                      :summary       (:summary failed)
                      :green-subject (:subject last-green)}))}))))
