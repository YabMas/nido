(ns nido.coordinator.view.activity
  "A workstream's activity as the work plane's readers ask for it: what is happening in it, read
   off its observation by `nido.coordinator.reading.activity`, and the one thing an observation
   holds that this band fetches — the claim a review takes inside a turn, which says only what that
   turn is doing (`observe`)."
  (:require
   [nido.coordinator.reading.activity :as reading]
   [nido.coordinator.record.activity :as claims]
   [nido.coordinator.record.records :as records]))

(def Observation
  "Everything `of` reads (`reading.activity/Observation`)."
  reading/Observation)

(def Activity
  "What `of` answers (`reading.activity/Activity`)."
  reading/Activity)

(def needs-categories
  "What needing the person can be (`reading.activity/needs-categories`)."
  reading/needs-categories)

(defn ^{:malli/schema [:=> [:cat [:map [:at [:maybe :keyword]] [:person? :any] [:drain? :any]]] :boolean]}
  owed-regardless?
  "Whether a workstream's move is owed though the recipe was never activated on it
   (`reading.activity/owed-regardless?`)."
  [placed]
  (reading/owed-regardless? placed))

(defn ^{:malli/schema [:=> [:cat :Observation] :Activity]}
  of
  "The workstream's activity, every facet of it from `obs` alone (`reading.activity/of`)."
  [obs]
  (reading/of obs))

;; ── What the records hold ───────────────────────────────────────────────────

(defn- with-progress
  "`claim` with its running round's progress beside it: the newest :progress record of its loop's
   stream in the core. A loop that has written none yet, or a core that cannot answer, leaves the
   claim as it was: the progress decorates the label and is never why a row says something is
   running."
  [project claim]
  (if-let [p (when-let [run-id (:run-id claim)]
               (try (:progress (records/newest-record (records/loop-key project run-id) :progress))
                    (catch Exception _ nil)))]
    (assoc claim :progress p)
    claim))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id] [:maybe :map]]}
  observe
  "The activity claim held against workstream `ws-id` right now, with its round's :progress when
   its loop stream holds one, or nil. Asked only while the core's turn on it is :working: a claim is
   never what says something runs, only what a running turn is doing."
  [project ws-id]
  (some->> (claims/read-live project ws-id) (with-progress project)))
