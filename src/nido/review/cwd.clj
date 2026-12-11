(ns nido.review.cwd
  "Which workstream a verb run at a directory works on."
  (:require [nido.coordinator.record.workstream :as ws]
            [nido.session.lifecycle :as lifecycle]))

(defn ^{:malli/schema [:=> [:cat :Path] :any]}
  project+ws-from-cwd
  "The workstream a verb run at `cwd` works on, as [project ws-id], or nil: the core turn's it runs
   in (`ws/turn-ws`), else the open one a unit of which has the session `cwd` is the worktree of
   (`ws/of-session`). A person's own session is no workstream's, so a verb run there names its
   workstream itself. Every verb that writes to or reads from \"its\" workstream finds it here."
  [cwd]
  (try
    (or (ws/turn-ws)
        (when-let [{:keys [project session]} (lifecycle/session-from-cwd cwd)]
          (when-let [ws-id (ws/of-session (keyword project) session)]
            [(keyword project) ws-id])))
    (catch Throwable _ nil)))
