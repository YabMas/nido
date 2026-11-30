(ns nido.executor.registry
  "The providers this build carries, behind one provider-neutral interface — the one place outside
   an adapter that names a provider.

   Every policy that names one lives here: the adapter each agent keyword maps to, the executor a
   turn runs on when its spec names none, the health check each provider answers. Its callers — the
   core's composition root, and `nido.coordinator.agent` for every call that is not a Turn — hold
   an agent only as an opaque keyword that configuration or a record gave them."
  (:require [nido.executor.claude :as claude]))

(def ^:private installed
  "Every installed provider by its agent keyword: how to build its Turn executor (nil for an
   adapter that runs no Turn) and the command line that says it can run."
  {:claude {:executor claude/executor
            :probe    ["claude" "--version"]}})

(defn ^{:malli/schema [:=> [:cat :map] :map]}
  executors
  "Every installed Turn executor by its keyword, each built from the core's `opts` — :add-dirs,
   the directories every run can reach, and :image, (fn [digest]) reading an image a spec names."
  [opts]
  (into {} (keep (fn [[k {:keys [executor]}]] (when executor [k (executor opts)]))) installed))

(defn ^{:malli/schema [:=> [:cat] :keyword]}
  default-executor
  "The keyword of the executor a turn whose spec names none runs on."
  []
  :claude)

(defn ^{:malli/schema [:=> [:cat] :map]}
  probes
  "The health check each installed provider answers, as {what argv}."
  []
  (into {} (map (fn [[k {:keys [probe]}]] [k probe])) installed))
