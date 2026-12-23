;; src/nido/coordinator/lane/reentry.clj
(ns nido.coordinator.lane.reentry
  "How far up the arc a workstream's records still stand, answered for a workstream the core holds.

   The reading is `nido.coordinator.reading.reentry`'s, pure over index rows and standings; `of`
   here fetches both, and the rest answers a record the caller already holds. Nothing is decided
   here, so a caller asking the lane and the position fold are told the same."
  (:require
   [nido.coordinator.reading.reentry :as reading]
   [nido.coordinator.record.generation :as generation]
   [nido.coordinator.record.standing :as standing]
   [nido.coordinator.record.workstream :as ws]))

(def stages
  "The arc stages re-entry can name, innermost first (`reading/stages`)."
  reading/stages)

(def trail-kinds
  "The entry kinds whose stage the position passes by presence alone, each with the arc stage it
   passes (`reading/trail-kinds`)."
  reading/trail-kinds)

(defn ^{:malli/schema [:=> [:cat :any] [:maybe :int]]} restart
  "The :seq of the newest `:phase-gate`, `:findings` or `:sent-back` on `w`, or nil
   (`reading/restart`)."
  [w]
  (reading/restart w))

(defn ^{:malli/schema [:=> [:cat :Workstream :int] :map]}
  trail-standing
  "How each trail kind on `w` stands against the design at `current`: {:current :records :stale}
   (`reading/trail-standing`)."
  [w current]
  (reading/trail-standing w current))

(defn ^{:malli/schema [:=> [:cat [:maybe :map] [:maybe :map] [:maybe :map]] [:maybe :map]]}
  current-standing
  "The standing that answers for a workstream's current records: the design's, else the baseline's,
   else the intent's (`reading/current-standing`)."
  [design-standing baseline-standing intent-standing]
  (reading/current-standing design-standing baseline-standing intent-standing))

(defn ^{:malli/schema [:=> [:cat :Workstream [:maybe :map]] [:maybe [:vector :map]]]}
  standing-trail-records
  "The trail records that stand on `w` since its newest restart, oldest first, or nil when it holds
   none (`reading/standing-trail-records`)."
  [w design]
  (reading/standing-trail-records w design))

(defn ^{:malli/schema [:=> [:cat :Workstream [:maybe :map]] [:maybe [:set :keyword]]]}
  standing-trail
  "The trail kinds that stand on `w` since its newest restart, or nil when it holds none
   (`reading/standing-trail`)."
  [w design]
  (reading/standing-trail w design))

(defn ^{:malli/schema [:=> [:cat :Workstream [:maybe :map] [:maybe :Standing] [:maybe :map]]
                        [:maybe :map]]}
  of*
  "Re-entry from what a caller already holds: the workstream record, its latest design, that
   design's standing and its newest baseline's (`reading/of*`)."
  [w design st bst]
  (reading/of* w design st bst))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id] [:maybe :map]]}
  of
  "Re-entry for a workstream, reading what it needs. The convenience arity, for
   callers holding nothing — a task, a test, a one-off. Everything on a render
   path should use `of*` with what it already has."
  [project ws-id]
  (when-let [w (ws/read-ws project ws-id)]
    (let [d (standing/governing-design project ws-id)
          b (ws/latest-entry project ws-id :baseline)]
      (of* (update w :entries generation/current-span) d (when d (standing/of-design project ws-id d))
           (when b (standing/of-baseline project ws-id b))))))
