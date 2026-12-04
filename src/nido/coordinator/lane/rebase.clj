(ns nido.coordinator.lane.rebase
  "The Lane's consumer of a project's main moving — the :main source's main-moved events.

   Tells every open workstream with an open unit in the project that the project's main moved, so
   its conductor directs the unit onto it [every-open-workstream-noted]. Which units already hold
   the new main is asked of each unit's working copy (`session-change/holds?`), never assumed. It
   reaches the core only through the functions boot hands it:
     :workstreams (fn [project]) -> [{:ws core-key :units [{:unit id :session name}]}], every open
                  core workstream with an open unit in the project, and those units
     :note!       (fn [ws event-id command]) -> the core's answer to `command` on `ws`, keyed by
                  the event and the workstream, so a run again commits nothing twice"
  (:require [nido.session.change :as change]))

(defn- holds-commit?
  "Whether `unit`'s working copy already holds `commit`; a working copy that cannot be read holds
   nothing, so its unit is told it owes the rebase and finds out for itself."
  [project {:keys [session]} commit]
  (try (boolean (change/holds? project session commit))
       (catch Exception _ false)))

(defn ^{:malli/schema [:=> [:cat :ProjectName :map :map] :any]}
  on-main-moved!
  "Consume one main-moved `event` of `project`: for every open core workstream with an open unit in
   the project, send :note-main-moved keyed by the event and the workstream, carrying the event's
   commit and the time it was observed, and naming the units whose working copy already holds the
   commit."
  [project {:keys [id commit observed-at]} {:keys [workstreams note!]}]
  (doseq [{:keys [ws units]} (workstreams project)]
    (note! ws id {:command     :note-main-moved
                  :project     (name project)
                  :commit      commit
                  :observed-at observed-at
                  :holding     (vec (for [u units :when (holds-commit? project u commit)] (:unit u)))})))
