(ns nido.coordinator.view.schedules
  "Every trigger whose source is a :schedule, as the person reads it: its cadence and missed-fire
   policy, whether it is enabled, paused, halted or a dry run, the next instant it will fire, and
   its runs' outcomes — read from the trigger configuration (`triggers/effective`, the built-ins
   among them), the schedule source's persisted state and the runs the core holds for the trigger.
   Pure read model: it writes nothing.

   A run's report is the output its Job's newest ended Attempt carried, whether it completed or
   failed — a command's NIDO-REPORT. What a run is shown as, and when a scheduled trigger is RED,
   are `nido.coordinator.reading.schedule`'s, over what is fetched for them here. Which triggers a
   project has scheduled, `red` reads from what the intake host recorded in the core, and says when
   nothing is recorded."
  (:require
   [nido.coordinator.daemon.breakers :as breakers]
   [nido.coordinator.daemon.halt :as halt]
   [nido.coordinator.reading.schedule :as reading]
   [nido.coordinator.record.clock :as clock]
   [nido.coordinator.record.records :as records]
   [nido.coordinator.record.triggers :as triggers]
   [nido.coordinator.source.registry :as sources]
   [nido.coordinator.source.schedule :as schedule]
   [nido.coordinator.source.state :as sst]
   [nido.platform.project :as project]))

(defn- scheduled-triggers [p]
  (filterv #(= :schedule (-> % :source :type)) (triggers/effective p)))

(defn- source-config
  "The source config the intake host starts `trigger`'s instance on, in `p`: its :source, tagged
   with its project."
  [p trigger]
  (assoc (:source trigger) :project p))

(defn- row
  "A scheduled trigger of `p` as a row, over `runs` of the project and the halt."
  [p trigger runs halted?]
  (let [src   (:source trigger)
        state (sst/read-state (sources/state-key (source-config p trigger)))
        now   (clock/now-iso)
        rs    (reading/trigger-runs runs (:name trigger))
        red   (reading/redness rs)]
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
  (reading/red (name project) (records/project-triggers project) (delay (records/runs project))))
