(ns nido.review.cwd
  "Which workstream a verb run at a directory works on."
  (:require [nido.coordinator.record.workstream :as ws]
            [nido.session.lifecycle :as lifecycle]))

(defn ^{:malli/schema [:=> [:cat :Path] :any]}
  session-ws
  "The open workstream a unit of which has the session `cwd` is in, as [project ws-id], or nil:
   what the directory alone says, whatever turn the process runs in. Throws when that could not be
   read, the core being out of reach."
  [cwd]
  (when-let [{:keys [project session]} (lifecycle/session-from-cwd cwd)]
    (when-let [ws-id (ws/of-session (keyword project) session)]
      [(keyword project) ws-id])))

(defn ^{:malli/schema [:=> [:cat :Path] :any]}
  owner
  "The workstream a verb run at `cwd` works on, as [project ws-id], or nil when none owns it: the
   core turn's it runs in (`ws/turn-ws`), else the open one a unit of which has the session `cwd` is
   the worktree of (`session-ws`). A person's own session is no workstream's, so a verb run there
   names its workstream itself. Throws when that could not be read, the core being out of reach."
  [cwd]
  (or (ws/turn-ws) (session-ws cwd)))

(defn ^{:malli/schema [:=> [:cat :Path] :any]}
  project+ws-from-cwd
  "`owner` of `cwd`, or nil also when it could not be read — which a caller that must not take one
   for the other asks `known-owner` for. Every verb that writes to or reads from \"its\" workstream
   finds it here."
  [cwd]
  (try (owner cwd) (catch Throwable _ nil)))

(defn ^{:malli/schema [:=> [:cat :Path] :any]}
  known-owner
  "`owner` of `cwd` for a verb that acts on the answer: when it could not be read, throws saying
   why and that the verb can be run again, marked `{:core :unreachable}`."
  [cwd]
  (try (owner cwd)
       (catch Throwable e
         (throw (ex-info (str "which workstream owns " cwd " could not be read: "
                              (or (ex-message e) (str (class e))) "\n  That is not the same as none owning it."
                              " Run this again once the core answers; bb nido:core:status says whether it does.")
                         {:core :unreachable} e)))))

(defn ^{:malli/schema [:=> [:cat fn? fn?] :any]}
  refusing-unread
  "What `f` answers, or, when it met an owner `known-owner` could not read, what `refuse` answers of
   why."
  [refuse f]
  (try (f)
       (catch clojure.lang.ExceptionInfo e
         (if (= :unreachable (:core (ex-data e))) (refuse (ex-message e)) (throw e)))))
