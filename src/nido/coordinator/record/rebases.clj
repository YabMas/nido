(ns nido.coordinator.record.rebases
  "What each commit of a project's workstreams said about its moving main, as facts a reader of the
   rebase figures counts: the conductor turns it started and whether a moved main alone woke them,
   the rebases it recorded and who made them, and the rebases owed once it was made.

   HIDES that this is read from the core's log rather than its state — a moment since passed is in no
   state — how an inbox item's kind is read off the id a turn heard it by, and how an entry says the
   core made the rebase. Read on the JVM, which the log is opened on."
  (:require [clojure.edn :as edn]
            [clojure.string :as str]
            [nido.core.client :as client]
            [nido.core.domain :as d]
            [nido.platform.core :as core]))

(def ^:private moved-main-items
  "The kinds of inbox item a moved main causes: the note each move left in the inbox before the core
   made the rebase itself, and a rebase the core handed over."
  #{"main-moved" "rebase-handed-over"})

(defn- item-kind
  "The kind in an inbox item's id, \"#<tx>.<i>[.<k>] <kind>[ <job>]\"."
  [id]
  (second (str/split (str id) #" ")))

(defn- by-core?
  "Whether `events` hold an entry saying the core made the rebase of `unit`."
  [events unit]
  (boolean (some (fn [{:keys [event row content]}]
                   (when (and (= :entry-appended event) (= :rebased (keyword (:kind row))))
                     ;; the row says it: the log keeps a :rebased entry's row, not its content
                     (let [e (try (edn/read-string {:default (fn [_ v] v)} (str content)) (catch Exception _ nil))]
                       (and (= unit (or (:unit row) (:unit e))) (= :core (or (:by row) (:by e)))))))
                 events)))

(defn- moved
  "`moves`, a project's main moves as [observed-at commit] oldest first, with `commit` seen to be its
   main at `t`. A note of the commit the main already moved to, read by another stream, is that move:
   the earliest any stream saw it is when the main moved there. One after the main moved elsewhere
   is a move of its own."
  [moves t commit]
  (->> (conj (vec moves) [t commit])
       (sort-by first)
       (partition-by second)
       (mapv first)))

(defn- seen
  "`observed` — each project's main moves, [observed-at commit] oldest first — with what transaction
   `tx` noted, and the newest main of each project its state holds."
  [observed {:keys [events state]}]
  (as-> observed o
    (reduce (fn [o {:keys [event project commit observed-at]}]
              (cond-> o
                (and (= :main-moved-noted event) (int? observed-at))
                (update project moved observed-at commit)))
            o events)
    (reduce-kv (fn [o project {:keys [commit observed-at]}]
                 (cond-> o
                   (and commit (int? observed-at))
                   (update project moved observed-at commit)))
               o (or (:mains state) {}))))

(defn- move-to
  "When `project`'s main last moved to `commit` by time `at` (any time where `at` is nil), of
   `observed`, or nil."
  [observed project commit at]
  (some (fn [[t c]] (when (and (= c commit) (or (nil? at) (<= t at))) t))
        (rseq (vec (get observed project)))))

(defn- facts
  "Transaction `tx` of the log as what it says about the moved main, `observed` holding each
   project's main moves, this transaction's notes included: a rebase is paired with the newest move
   to the main it was onto, so a main that moved away and back is timed from its move back."
  ([tx] (facts (seen {} tx) tx))
  ([observed {:keys [ws at events state]}]
  (let [main (fn [unit] (get-in state [:mains (get-in state [:units unit :project])]))]
    {:ws ws :at at
     ;; a Job started for no unit is a conductor's turn
     :turns    (vec (for [{:keys [event unit hears]} events
                          :when (and (= :job-started event) (nil? unit))]
                      {:moved-main-alone? (boolean (and (seq hears) (every? (comp moved-main-items item-kind) hears)))}))
     :recorded (vec (for [{:keys [event unit onto]} events
                          :when (#{:rebase-recorded :rebase-failure-recorded} event)
                          :let [made? (= :rebase-recorded event)
                                ;; the main it was onto, even where a newer one was noted meanwhile
                                observed-at (move-to observed (get-in state [:units unit :project]) onto at)]]
                      (cond-> {:unit unit :onto onto
                               :how  (if made? :rebased :failed)
                               :by   (if (and made? (by-core? events unit)) :core :agent)}
                        (int? observed-at) (assoc :observed-at observed-at))))
     ;; an agent's Job started as the rebase its unit owed: handed to an agent, whether or not the
     ;; state says so — history from before the core handed rebases over never did
     :handed   (vec (for [{:keys [event unit spec rebase-onto] :as e} events
                          :let [onto (or rebase-onto (:rebase-onto spec))]
                          :when (and (= :job-started event) unit (string? onto)
                                     (not (d/core-rebase? {:unit unit :spec spec})))]
                      {:unit unit :onto onto}))
     :owed     (mapv #(select-keys % [:unit :onto :by]) (d/rebases-owed state))
     :mains    (into {} (for [unit (keys (:units state))] [unit (:commit (main unit))]))})))

(defn ^{:malli/schema [:=> [:cat :project/id fn? :any] :any]}
  walk
  "Reduce `f` from `init` over every commit to a workstream of `project`, oldest first, each
     {:ws :at      the workstream's key, and when it was committed: epoch ms, or nil where the store
                   it was carried from kept no time
      :turns       [{:moved-main-alone? b}], the conductor turns it started
      :recorded    [{:unit :onto :how :by [:observed-at]}], the rebases it recorded — :how :rebased
                   or :failed, :by :core or :agent, :observed-at when the main it was onto was seen
                   to move there
      :handed      [{:unit :onto}], the rebases an agent's Job was started as
      :owed        [{:unit :onto :by}], the rebases owed after it
      :mains       {unit commit}, each unit's project's newest noted main after it}"
  [project f init]
  (let [step (fn [[observed acc] tx]
               (let [observed (seen observed tx)
                     acc      (f acc (facts observed tx))]
                 (if (reduced? acc)
                   (reduced [observed @acc])
                   [observed acc])))]
    (second ((requiring-resolve 'nido.core.store/history)
             (str (core/nido-root) "/core/core.db") (client/ws-key project "") step [{} init]))))
