(ns nido.test.lifecycle
  "A session the lifecycle verbs can act on without nido's runtime: a worktree that exists under a
   temp nido home, and every collaborator a verb reaches past the registry stubbed — the
   container's up, down and destroy, whether one runs (unanswered), the end of its chats, each service's release, the session home, the down's commit
   and the failure record."
  (:require
   [babashka.fs :as fs]
   [nido.platform.core :as core]
   [nido.platform.lock :as lock]
   [nido.session.container :as csession]
   [nido.session.declared :as declared]
   [nido.session.engine :as engine]
   [nido.session.failure :as failure]
   [nido.session.launcher :as launcher]
   [nido.session.lifecycle :as lifecycle]
   [nido.session.profiles :as profiles]
   [nido.session.service-job :as service-job]
   [nido.session.state]))

(def lock-name
  "The lock every verb on session `feat` of `brian` holds."
  "session-brian--feat")

(defn ^{:malli/schema [:=> [:cat :map [:=> [:cat :string :map] :any]] :any]}
  with-session
  "Call `(f wt rec)` with session `feat` of project `brian` at worktree `wt`, which exists, in
   a registry of its own, and `rec` a map of atoms recording what the verbs did: :up, :down,
   :destroy and :release (the arguments each container call took, in order), :spawned (the names of
   background bring-ups),
   :homes (each home written, with whether its design was rendered), :downs (each down
   committed) and :kept (each failure kept).

   `up` stands in for the container's bring-up — called with its ctx, answering what it would
   (by default `{:container \"c\" :route \"r\"}`); `profile` is the profile a start resolves."
  [{:keys [up profile] :or {profile {:services :all :worktree {:strategy :jj}}}} f]
  (let [tmp (fs/create-temp-dir)
        wt  (str (fs/create-dirs (fs/path tmp "worktrees" "feat")))
        rec (into {} (map (fn [k] [k (atom [])])) [:up :down :destroy :release :spawned :homes :downs :kept])]
    (try
      (with-redefs [core/nido-home                               (constantly (str tmp))
                    lock/locks-dir                               (constantly (fs/path tmp "locks"))
                    lifecycle/resolve-project                    (constantly ["brian" {:directory (str tmp)}])
                    lifecycle/worktree-path                      (constantly wt)
                    nido.session.lifecycle/jj-worktree-poisoned? (constantly false)
                    nido.session.lifecycle/spawn-boot!           (fn [name _ _] (swap! (:spawned rec) conj name) 4321)
                    engine/load-session-edn                      (constantly {:services []})
                    engine/read-session-edn                      (constantly {:services []})
                    engine/write-profile-for-session!            (constantly nil)
                    profiles/resolve-profile                     (constantly profile)
                    csession/up!                                 (fn [_ ctx _]
                                                                   (swap! (:up rec) conj ctx)
                                                                   (if up (up ctx) {:container "c" :route "r"}))
                    nido.session.state/registry-file-path        (delay (str (fs/path tmp "registry.edn")))
                    csession/runs?                               (constantly nil)
                    csession/end-chats!                          (constantly {:gone 0})
                    csession/down!                               (fn [_ ctx]
                                                                   (swap! (:down rec) conj ctx)
                                                                   {:container "c" :did :stopped})
                    csession/destroy!                            (fn [_ ctx _]
                                                                   (swap! (:destroy rec) conj ctx)
                                                                   {:container "c"})
                    declared/release!                            (fn [_ _ _ name dir]
                                                                   (swap! (:release rec) conj [name dir])
                                                                   [])
                    launcher/write-artifacts!                    (fn [ctx _]
                                                                   (swap! (:homes rec) conj
                                                                          (assoc ctx :design? launcher/*render-design?*)))
                    service-job/commit-down!                     (fn [& args]
                                                                   (swap! (:downs rec) conj (vec args))
                                                                   {:answer :committed})
                    failure/record!                              (fn [attempt _]
                                                                   (swap! (:kept rec) conj attempt)
                                                                   {:id (str "F" (count @(:kept rec)))})]
        (f wt rec))
      (finally (fs/delete-tree tmp)))))
