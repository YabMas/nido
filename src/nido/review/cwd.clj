(ns nido.review.cwd
  "Which workstream a verb run at a directory works on."
  (:require [nido.coordinator.record.workstream :as ws]
            [nido.session.lifecycle :as lifecycle]))

(defn ^{:malli/schema [:=> [:cat :Path] :any]}
  owner
  "The workstream a verb run at `cwd` works on, as [project ws-id], or nil when none owns it: the
   core turn's it runs in (`ws/turn-ws`), else the open one a unit of which has the session `cwd` is
   the worktree of (`ws/of-session`). A person's own session is no workstream's, so a verb run there
   names its workstream itself. Throws when that could not be read, the core being out of reach."
  [cwd]
  (or (ws/turn-ws)
      (when-let [{:keys [project session]} (lifecycle/session-from-cwd cwd)]
        (when-let [ws-id (ws/of-session (keyword project) session)]
          [(keyword project) ws-id]))))

(defn ^{:malli/schema [:=> [:cat :Path] :any]}
  project+ws-from-cwd
  "`owner` of `cwd`, or nil also when it could not be read — which a caller that must not take one
   for the other asks `owner` for. Every verb that writes to or reads from \"its\" workstream finds
   it here."
  [cwd]
  (try (owner cwd) (catch Throwable _ nil)))
